package org.taskplan.server.api;

import jakarta.servlet.http.HttpServletResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.function.Predicate;
import org.springframework.context.event.ContextClosedEvent;
import org.springframework.context.event.EventListener;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.taskplan.server.TaskplanProperties;
import org.taskplan.server.core.ApiExceptions.ForbiddenException;
import org.taskplan.server.core.ApiExceptions.GoneException;
import org.taskplan.server.core.ApiExceptions.InvalidException;
import org.taskplan.server.core.ApiExceptions.TooManyRequestsException;
import org.taskplan.server.core.Event;
import org.taskplan.server.core.Event.EventType;
import org.taskplan.server.core.ListQuery;
import org.taskplan.server.core.ListResult;
import org.taskplan.server.core.Plans;
import org.taskplan.server.core.Resource;
import org.taskplan.server.core.ResourceKey;
import org.taskplan.server.core.ResourceStore;
import org.taskplan.server.core.Selectors;
import org.taskplan.server.core.TypeCatalog;
import org.taskplan.server.core.TypeDefinition;
import org.taskplan.server.operators.webhook.WebhookSubscriptions;
import org.taskplan.server.ratelimit.WatchBudget;
import org.taskplan.server.security.ApiKeys;
import org.taskplan.server.security.Authorizer;
import org.taskplan.server.security.Principal;
import org.taskplan.server.security.Principals;
import org.taskplan.server.security.Verb;
import org.taskplan.server.watch.WatchFilter;
import org.taskplan.server.watch.WatchHub;

/**
 * The watch endpoints (PRD.md, Watch): one type within a plan, and several types across every plan for operators.
 *
 * <p>Streams are NDJSON, or server-sent events with {@code Accept: text/event-stream}; {@link WatchStream} describes the
 * events. A watch starts after {@code sinceVersion}, typically the {@code version} of a list; without it, it delivers
 * new events only. An SSE reconnect carries {@code Last-Event-ID}, which wins over the {@code sinceVersion} of the
 * original URL. A revision that is no longer retained is {@code compacted} (410): list again. With
 * {@code sendInitialEvents=true} (no resume) the stream first sends the current matching objects as ADDED events, then a
 * bookmark at the revision they were read at.
 *
 * <p>A handler blocks its request thread for the life of the stream. Requests run on virtual threads, so an idle watch
 * costs a parked thread and a connection, and needs none of Spring MVC's async dispatch or its timeout.
 */
@RestController
public class WatchController {

    private static final String LAST_EVENT_ID = "Last-Event-ID";

    /** Holder of the watch budget for a request without a principal; such a request is never authorised, so this is a guard. */
    private static final String ANONYMOUS_HOLDER = "anonymous";

    /** Retry-After sent with a refused watch: a stream of the caller ends within the watch timeout, so a short wait is enough. */
    private static final Duration WATCH_RETRY_AFTER = Duration.ofSeconds(10);

    /** Attempts to read the initial state of several types at one revision before giving up. */
    private static final int SNAPSHOT_ATTEMPTS = 5;

    private final ResourceStore store;
    private final TypeCatalog types;
    private final Plans plans;
    private final WatchHub hub;
    private final TaskplanProperties.Watch settings;
    private final WatchStream stream;
    private final Authorizer authorizer;
    private final TaskplanProperties.RateLimit rateLimit;
    private final WatchBudget watchBudget;

    public WatchController(
            ResourceStore store,
            TypeCatalog types,
            Plans plans,
            WatchHub hub,
            TaskplanProperties properties,
            Authorizer authorizer) {
        this.store = store;
        this.types = types;
        this.plans = plans;
        this.hub = hub;
        this.settings = properties.watch();
        this.stream = new WatchStream(hub, settings.heartbeat());
        this.authorizer = authorizer;
        this.rateLimit = properties.rateLimit();
        this.watchBudget = new WatchBudget(rateLimit.watchesPerPrincipal());
    }

    /**
     * The access filter of a watch: events of types the request's principal may not watch are dropped, on every event, so a
     * permission revoked mid-stream stops the events too.
     */
    private Predicate<Event> accessFilter() {
        return Principals.current().map(authorizer::watchAccess).orElse(event -> true);
    }

    /**
     * Watches {@code type} as seen from {@code plan}: its own objects, and its ancestors' unless {@code inherit} is false.
     * With {@code subtree=true} it watches the plan's objects and those of all its sub-plans instead (exclusive with
     * {@code inherit=true}). The selectors are those of a list.
     */
    @GetMapping(value = "/api/v1/plans/{plan}/{type}", params = "watch=true")
    public void watchPlan(
            @PathVariable String plan,
            @PathVariable String type,
            @RequestParam(name = "inherit", required = false) Boolean inheritParam,
            @RequestParam(name = "subtree", defaultValue = "false") boolean subtree,
            @RequestParam(name = "labelSelector", required = false) String labelSelector,
            @RequestParam(name = "fieldSelector", required = false) String fieldSelector,
            @RequestParam(name = "sinceVersion", required = false) Long sinceVersion,
            @RequestParam(name = "sendInitialEvents", defaultValue = "false") boolean sendInitialEvents,
            @RequestParam(name = "timeoutSeconds", required = false) Long timeoutSeconds,
            @RequestHeader(name = LAST_EVENT_ID, required = false) String lastEventId,
            @RequestHeader(name = HttpHeaders.ACCEPT, defaultValue = MediaType.ALL_VALUE) String accept,
            HttpServletResponse response) {
        boolean inherit = ResourceController.inheritFor(inheritParam, subtree);
        TypeDefinition definition = ResourceController.definitionFor(types, plan, type);
        authorizer.check(type, Verb.WATCH);
        Selectors.FieldSelector fields = Selectors.FieldSelector.parse(fieldSelector);
        ResourceController.checkDeclared(definition, fields, List.of());
        plans.requireExists(plan);
        WatchFilter filter = new WatchFilter(
                type,
                subtree || !inherit ? Set.of(plan) : WatchFilter.inheritedScope(plan),
                subtree,
                Selectors.LabelSelector.parse(labelSelector),
                fields,
                accessFilter());
        open(filter, sinceVersion, sendInitialEvents, timeoutSeconds, lastEventId, accept, response);
    }

    /** Watches the comma-separated {@code types} (registered types, or {@code plan}) in every plan. */
    @GetMapping("/api/v1/watch")
    public void watchTypes(
            @RequestParam(name = "types", defaultValue = "") String typeList,
            @RequestParam(name = "labelSelector", required = false) String labelSelector,
            @RequestParam(name = "sinceVersion", required = false) Long sinceVersion,
            @RequestParam(name = "sendInitialEvents", defaultValue = "false") boolean sendInitialEvents,
            @RequestParam(name = "timeoutSeconds", required = false) Long timeoutSeconds,
            @RequestHeader(name = LAST_EVENT_ID, required = false) String lastEventId,
            @RequestHeader(name = HttpHeaders.ACCEPT, defaultValue = MediaType.ALL_VALUE) String accept,
            HttpServletResponse response) {
        Set<String> watched = new LinkedHashSet<>();
        for (String name : typeList.split(",")) {
            String type = name.trim();
            if (type.isEmpty()) {
                continue;
            }
            if (!type.equals(Plans.TYPE)) {
                types.get(type); // unknown types are a 404
            }
            watched.add(type);
        }
        if (watched.isEmpty()) {
            throw new InvalidException("types must name at least one resource type");
        }
        // Types the principal may not watch are dropped; the watch is refused only when none is left.
        Optional<Principal> principal = Principals.current();
        if (principal.isPresent()) {
            watched = authorizer.watchable(principal.get(), watched);
            if (watched.isEmpty()) {
                throw new ForbiddenException(
                        "forbidden: " + principal.get().id() + " may not watch the requested types");
            }
        }
        WatchFilter filter = new WatchFilter(
                watched, Set.of(), false, Selectors.LabelSelector.parse(labelSelector), null, accessFilter());
        open(filter, sinceVersion, sendInitialEvents, timeoutSeconds, lastEventId, accept, response);
    }

    /** Ends every stream before the web server drains requests, which would otherwise wait for them. */
    @EventListener(ContextClosedEvent.class)
    public void onShutdown() {
        hub.close();
    }

    /**
     * Opens the stream within the watch budget of the caller (PRD.md, Limits: watch streams per principal). The slot is given
     * back when the stream ends, however it ends.
     *
     * @throws TooManyRequestsException (429) when the caller already holds its maximum number of watch streams
     */
    private void open(
            WatchFilter filter,
            Long sinceVersion,
            boolean sendInitialEvents,
            Long timeoutSeconds,
            String lastEventId,
            String accept,
            HttpServletResponse response) {
        if (!rateLimit.enabled()) {
            openStream(filter, sinceVersion, sendInitialEvents, timeoutSeconds, lastEventId, accept, response);
            return;
        }
        String holder = Principals.current().map(Principal::id).orElse(ANONYMOUS_HOLDER);
        if (!watchBudget.tryAcquire(holder)) {
            throw new TooManyRequestsException(
                    "too many open watch streams for this principal (limit " + rateLimit.watchesPerPrincipal()
                            + "); close one and retry",
                    WATCH_RETRY_AFTER);
        }
        try {
            openStream(filter, sinceVersion, sendInitialEvents, timeoutSeconds, lastEventId, accept, response);
        } finally {
            watchBudget.release(holder);
        }
    }

    private void openStream(
            WatchFilter filter,
            Long sinceVersion,
            boolean sendInitialEvents,
            Long timeoutSeconds,
            String lastEventId,
            String accept,
            HttpServletResponse response) {
        WatchStream.Format format = WatchStream.Format.fromAccept(accept);
        Duration timeout = timeout(timeoutSeconds);
        if (sendInitialEvents) {
            if (sinceVersion != null || (lastEventId != null && !lastEventId.isBlank())) {
                throw new InvalidException("sendInitialEvents=true cannot be combined with sinceVersion or "
                        + LAST_EVENT_ID + " (reason: initial-events-with-resume)");
            }
            // The watch starts after the snapshot's revision, so it replays what was committed after the snapshot was
            // read.
            Snapshot snapshot = initialState(filter);
            stream.run(
                    hub.subscribe(snapshot.revision(), filter, settings.queueCapacity()),
                    snapshot.revision(),
                    snapshot.events(),
                    format,
                    timeout,
                    response);
            return;
        }
        long since = since(sinceVersion, lastEventId);
        stream.run(hub.subscribe(since, filter, settings.queueCapacity()), since, List.of(), format, timeout, response);
    }

    /** The objects a watch's filter matches, as ADDED events, read at one revision. */
    private record Snapshot(long revision, List<Event> events) {}

    /**
     * The current objects the filter matches, read at one revision: the list semantics of its types, plans and selectors.
     * Each type is listed by its own call, so the lists are repeated until they all report the same revision.
     *
     * @throws TooManyRequestsException when writes keep moving the revision while the types are listed
     */
    private Snapshot initialState(WatchFilter filter) {
        for (int attempt = 0; attempt < SNAPSHOT_ATTEMPTS; attempt++) {
            List<ListResult> lists = new ArrayList<>();
            for (String type : filter.types()) {
                lists.add(store.list(new ListQuery(
                        type, filter.plans(), false, filter.labels(), filter.fields(), List.of(), 0, null)));
            }
            long revision = lists.getFirst().revision();
            if (lists.stream().anyMatch(list -> list.revision() != revision)) {
                continue;
            }
            List<Event> events = new ArrayList<>();
            for (ListResult list : lists) {
                for (Resource item : list.items()) {
                    Resource shown = WebhookSubscriptions.redact(ApiKeys.redact(item));
                    Event added = new Event(EventType.ADDED, ResourceKey.of(shown), shown.version(), shown);
                    Event delivered = filter.deliver(added);
                    if (delivered != null) {
                        events.add(delivered);
                    }
                }
            }
            events.sort(Comparator.comparingLong(Event::version));
            return new Snapshot(revision, events);
        }
        throw new TooManyRequestsException("the watched types kept changing while the initial state was read; retry");
    }

    private long since(Long sinceVersion, String lastEventId) {
        Long since = sinceVersion;
        if (lastEventId != null && !lastEventId.isBlank()) {
            if (!lastEventId.trim().matches("\\d{1,18}")) {
                throw new InvalidException(LAST_EVENT_ID + " must be a revision, got " + lastEventId);
            }
            since = Long.valueOf(lastEventId.trim());
        }
        if (since == null) {
            return hub.latestRevision();
        }
        if (since < 0) {
            throw new InvalidException("sinceVersion must not be negative, got " + since);
        }
        long current = store.currentRevision();
        if (since > current) {
            // The store was reset or restored; the client's state belongs to another history.
            throw new GoneException("revision " + since + " is ahead of the current revision " + current);
        }
        return since;
    }

    private Duration timeout(Long seconds) {
        if (seconds == null) {
            return settings.timeout();
        }
        if (seconds < 1) {
            throw new InvalidException("timeoutSeconds must be positive, got " + seconds);
        }
        return seconds >= settings.timeout().toSeconds() ? settings.timeout() : Duration.ofSeconds(seconds);
    }
}
