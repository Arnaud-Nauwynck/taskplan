package org.taskplan.server.api;

import jakarta.servlet.http.HttpServletResponse;
import java.time.Duration;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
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
import org.taskplan.server.core.ApiExceptions.GoneException;
import org.taskplan.server.core.ApiExceptions.InvalidException;
import org.taskplan.server.core.Plans;
import org.taskplan.server.core.ResourceStore;
import org.taskplan.server.core.Selectors;
import org.taskplan.server.core.TypeCatalog;
import org.taskplan.server.core.TypeDefinition;
import org.taskplan.server.watch.WatchFilter;
import org.taskplan.server.watch.WatchHub;

/**
 * The watch endpoints (PRD.md, Watch): one type within a plan, and several types across every plan for operators.
 *
 * <p>Streams are NDJSON, or server-sent events with {@code Accept: text/event-stream}; {@link WatchStream} describes the
 * events. A watch starts after {@code sinceVersion}, typically the {@code version} of a list; without it, it delivers
 * new events only. An SSE reconnect carries {@code Last-Event-ID}, which wins over the {@code sinceVersion} of the
 * original URL. A revision that is no longer retained is {@code compacted} (410): list again.
 *
 * <p>A handler blocks its request thread for the life of the stream. Requests run on virtual threads, so an idle watch
 * costs a parked thread and a connection, and needs none of Spring MVC's async dispatch or its timeout.
 */
@RestController
public class WatchController {

    private static final String LAST_EVENT_ID = "Last-Event-ID";

    private final ResourceStore store;
    private final TypeCatalog types;
    private final Plans plans;
    private final WatchHub hub;
    private final TaskplanProperties.Watch settings;
    private final WatchStream stream;

    public WatchController(
            ResourceStore store, TypeCatalog types, Plans plans, WatchHub hub, TaskplanProperties properties) {
        this.store = store;
        this.types = types;
        this.plans = plans;
        this.hub = hub;
        this.settings = properties.watch();
        this.stream = new WatchStream(hub, settings.heartbeat());
    }

    /**
     * Watches {@code type} as seen from {@code plan}: its own objects, and its ancestors' unless {@code inherit} is false.
     * The selectors are those of a list.
     */
    @GetMapping(value = "/api/v1/plans/{plan}/{type}", params = "watch=true")
    public void watchPlan(
            @PathVariable String plan,
            @PathVariable String type,
            @RequestParam(name = "inherit", defaultValue = "true") boolean inherit,
            @RequestParam(name = "labelSelector", required = false) String labelSelector,
            @RequestParam(name = "fieldSelector", required = false) String fieldSelector,
            @RequestParam(name = "sinceVersion", required = false) Long sinceVersion,
            @RequestParam(name = "timeoutSeconds", required = false) Long timeoutSeconds,
            @RequestHeader(name = LAST_EVENT_ID, required = false) String lastEventId,
            @RequestHeader(name = HttpHeaders.ACCEPT, defaultValue = MediaType.ALL_VALUE) String accept,
            HttpServletResponse response) {
        TypeDefinition definition = ResourceController.definitionFor(types, plan, type);
        Selectors.FieldSelector fields = Selectors.FieldSelector.parse(fieldSelector);
        ResourceController.checkDeclared(definition, fields, List.of());
        plans.requireExists(plan);
        WatchFilter filter = new WatchFilter(
                type,
                inherit ? WatchFilter.inheritedScope(plan) : Set.of(plan),
                false,
                Selectors.LabelSelector.parse(labelSelector),
                fields,
                null);
        open(filter, sinceVersion, timeoutSeconds, lastEventId, accept, response);
    }

    /** Watches the comma-separated {@code types} (registered types, or {@code plan}) in every plan. */
    @GetMapping("/api/v1/watch")
    public void watchTypes(
            @RequestParam(name = "types", defaultValue = "") String typeList,
            @RequestParam(name = "labelSelector", required = false) String labelSelector,
            @RequestParam(name = "sinceVersion", required = false) Long sinceVersion,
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
        WatchFilter filter =
                new WatchFilter(watched, Set.of(), false, Selectors.LabelSelector.parse(labelSelector), null, null);
        open(filter, sinceVersion, timeoutSeconds, lastEventId, accept, response);
    }

    /** Ends every stream before the web server drains requests, which would otherwise wait for them. */
    @EventListener(ContextClosedEvent.class)
    public void onShutdown() {
        hub.close();
    }

    private void open(
            WatchFilter filter,
            Long sinceVersion,
            Long timeoutSeconds,
            String lastEventId,
            String accept,
            HttpServletResponse response) {
        WatchStream.Format format = WatchStream.Format.fromAccept(accept);
        Duration timeout = timeout(timeoutSeconds);
        long since = since(sinceVersion, lastEventId);
        stream.run(hub.subscribe(since, filter, settings.queueCapacity()), since, format, timeout, response);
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
