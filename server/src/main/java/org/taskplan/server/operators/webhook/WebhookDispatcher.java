package org.taskplan.server.operators.webhook;

import java.io.IOException;
import java.net.http.HttpClient;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.taskplan.server.core.ApiException;
import org.taskplan.server.core.ApiExceptions.GoneException;
import org.taskplan.server.core.Event;
import org.taskplan.server.core.Event.EventType;
import org.taskplan.server.core.ListResult;
import org.taskplan.server.core.Resource;
import org.taskplan.server.core.ResourceCodec;
import org.taskplan.server.core.ResourceKey;
import org.taskplan.server.core.SecretFields;
import org.taskplan.server.operators.client.ApiClient;
import org.taskplan.server.operators.client.ApiClient.ApiWatch;
import org.taskplan.server.operators.client.ApiClient.ListOptions;
import org.taskplan.server.operators.client.ApiClient.WatchOptions;
import org.taskplan.server.operators.reconcile.LeaderElection;
import org.taskplan.server.watch.WatchItem;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * The built-in webhook dispatcher (PRD.md, D13). For every active {@code webhook-subscription} it watches the subscription's
 * types, in the subscription's own plan and its sub-plans (every plan for one in {@code root}), from a persisted cursor, and
 * POSTs each matching change to the URL.
 *
 * <ul>
 *   <li>Cursor: the global revision up to which every matching change has been delivered. It is kept in the subscription's
 *       {@code status.revision}, so a restart resumes where it stopped. A new subscription starts at its own version, and
 *       that cursor is written at once.
 *   <li>Order and at-least-once: changes are delivered in version order, and a change is retried until the subscriber answers
 *       2xx. A failed change stops the subscription's batch, so the later changes wait behind it.
 *   <li>Backoff: after a failure the next attempt waits 1 s, doubled per further consecutive failure, up to 1 h.
 *   <li>Disable: after {@value #MAX_FAILURES} consecutive failures the subscription is patched to {@code active: false}. Setting
 *       it back to true re-arms it.
 *   <li>Identity and signature: {@link WebhookSender} adds {@code Taskplan-Event}, a delivery id stable across the retries of
 *       one change, and {@code Taskplan-Signature} (HMAC-SHA256 with the secret) when there is one.
 * </ul>
 *
 * <p>The {@code webhook-subscription} type itself is never delivered: the cursor is written into the subscription, and delivering
 * those writes would loop. Runs as the {@code system:webhook} principal, leads through the lease {@code operator.webhook} when an
 * election is given, and runs a cycle periodically.
 */
public final class WebhookDispatcher implements AutoCloseable {

    /** The operator name: its leader lease is {@code operator.webhook}. */
    public static final String NAME = "webhook";

    /** Consecutive failed deliveries after which a subscription is set inactive. */
    public static final int MAX_FAILURES = 10;

    /** Longest wait before a retry. */
    static final Duration MAX_BACKOFF = Duration.ofHours(1);

    /** Shortest wait before a retry; doubled for each further consecutive failure. */
    static final Duration BASE_BACKOFF = Duration.ofSeconds(1);

    /** How long a watch waits for a change before it reports a bookmark. */
    static final Duration IDLE = Duration.ofMillis(100);

    /** Most changes read from one type in one cycle; more wait for the next cycle. */
    static final int MAX_READ_PER_TYPE = 1000;

    private static final Logger LOG = LoggerFactory.getLogger(WebhookDispatcher.class);
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final int PAGE_SIZE = 500;

    private final ApiClient api;
    private final Clock clock;
    private final LeaderElection election;
    private final Duration period;
    private final WebhookSender sender;
    private final ScheduledExecutorService executor;

    /** Cursor per subscription: every matching change up to it has been delivered. Starts from {@code status.revision}. */
    private final Map<ResourceKey, Long> cursors = new HashMap<>();

    /** Earliest time of the next attempt per subscription, after a failure. */
    private final Map<ResourceKey, Instant> nextAttempt = new HashMap<>();

    /**
     * @param api the client, running as {@code system:webhook}
     * @param clock the time source for backoff
     * @param election the leader election, or {@code null} for a single replica that always leads
     * @param period the delay between two cycles
     * @param http the HTTP client for deliveries
     */
    public WebhookDispatcher(ApiClient api, Clock clock, LeaderElection election, Duration period, HttpClient http) {
        this.api = api;
        this.clock = clock;
        this.election = election;
        this.period = period;
        this.sender = new WebhookSender(http);
        this.executor = Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread thread = new Thread(runnable, "taskplan-webhook");
            thread.setDaemon(true);
            return thread;
        });
    }

    /** The HTTP client of the deliveries: a 10 s timeout per request, no redirects followed. */
    public static HttpClient defaultHttpClient() {
        return HttpClient.newBuilder()
                .connectTimeout(WebhookSender.TIMEOUT)
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
    }

    /** Starts the periodic cycle. */
    public void start() {
        long millis = period.toMillis();
        executor.scheduleWithFixedDelay(this::tickSafely, millis, millis, TimeUnit.MILLISECONDS);
    }

    @Override
    public void close() {
        executor.shutdownNow();
    }

    /** One leader step, then a cycle when this replica leads; errors are logged and the next tick runs. */
    void tickSafely() {
        try {
            if (election == null || election.tick()) {
                runCycle();
            }
        } catch (RuntimeException e) {
            LOG.warn("webhook cycle failed", e);
        }
    }

    /**
     * One dispatch cycle over a fresh list of the subscriptions.
     *
     * @return the number of changes delivered in this cycle
     */
    public int runCycle() {
        List<Resource> subscriptions = listAll();
        // ids are unique only along one branch of the plan tree: sibling plans may both hold a subscription of one name
        Set<ResourceKey> present = new HashSet<>();
        int delivered = 0;
        for (Resource subscription : subscriptions) {
            present.add(ResourceKey.of(subscription));
            try {
                delivered += dispatch(subscription);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            } catch (RuntimeException e) {
                // one broken subscription does not hold back the others; it is retried next cycle
                LOG.warn("webhook subscription {} could not be dispatched: {}", subscription.id(), e.getMessage());
            }
        }
        cursors.keySet().retainAll(present);
        nextAttempt.keySet().retainAll(present);
        return delivered;
    }

    private int dispatch(Resource subscription) throws InterruptedException {
        String id = subscription.id();
        ResourceKey key = ResourceKey.of(subscription);
        JsonNode body = subscription.body();
        if (!isActive(body)) {
            return 0;
        }
        List<String> types = typesOf(body);
        if (types.isEmpty()) {
            return 0;
        }
        Instant now = clock.instant();
        Instant retryAt = nextAttempt.get(key);
        if (retryAt != null && now.isBefore(retryAt)) {
            return 0;
        }

        int failures = (int) longOf(body.path("status").path("consecutiveFailures"), 0);
        if (failures >= MAX_FAILURES) {
            // active again after a disable: the user re-armed it, so the earlier failures no longer count
            failures = 0;
            patchStatus(subscription, status -> status.put("consecutiveFailures", 0));
        }

        long cursor = cursors.computeIfAbsent(key, ignored -> initialCursor(subscription));
        List<Event> events = new ArrayList<>();
        long boundary = Long.MAX_VALUE;
        boolean capped = false;
        try {
            for (String type : types) {
                Drain drain = drain(subscription, type, cursor);
                events.addAll(drain.events());
                boundary = Math.min(boundary, drain.boundary());
                capped |= drain.capped();
            }
        } catch (GoneException gone) {
            // the changes after the cursor are no longer retained: they are lost, so resume from the current revision
            long revision = currentRevision(types.getFirst());
            LOG.warn(
                    "webhook subscription {}: changes before revision {} are no longer retained; resuming from it",
                    id,
                    revision);
            cursors.put(key, revision);
            patchStatus(subscription, status -> status.put("revision", revision));
            return 0;
        }

        Set<EventType> wanted = eventsOf(body);
        Set<String> wantedTypes = new HashSet<>(types);
        long upTo = boundary;
        List<Event> due = events.stream()
                .filter(event -> event.version() > cursor && event.version() <= upTo)
                .filter(event -> wanted.contains(event.type()))
                .filter(event -> wantedTypes.contains(event.key().type()))
                .sorted(Comparator.comparingLong(Event::version))
                .toList();

        String url = body.path("url").asString();
        String secret = secretOf(body);
        int delivered = 0;
        for (Event event : due) {
            try {
                sender.send(id, url, secret, event, bodyOf(event));
            } catch (IOException e) {
                recordFailure(subscription, e, failures + 1, now);
                return delivered;
            }
            delivered++;
            failures = 0;
            cursors.put(key, event.version());
            nextAttempt.remove(key);
            long version = event.version();
            patchStatus(subscription, status -> {
                status.put("revision", version);
                status.put("consecutiveFailures", 0);
            });
        }
        // every matching change up to the boundary has been delivered, so the cursor moves there
        if (boundary > cursor) {
            cursors.put(key, boundary);
            if (capped || delivered > 0) {
                patchStatus(subscription, status -> status.put("revision", upTo));
            }
        }
        return delivered;
    }

    private void recordFailure(Resource subscription, IOException cause, int count, Instant now) {
        String id = subscription.id();
        Duration delay = backoff(count);
        nextAttempt.put(ResourceKey.of(subscription), now.plus(delay));
        String error = String.valueOf(cause.getMessage());
        LOG.warn("webhook delivery for subscription {} failed ({} in a row, retry in {}): {}", id, count, delay, error);
        if (count >= MAX_FAILURES) {
            LOG.warn("webhook subscription {} disabled after {} consecutive failures", id, count);
            patchStatus(subscription, status -> {
                status.put("consecutiveFailures", count);
                status.put("lastError", error);
            });
            ObjectNode patch = JSON.createObjectNode();
            patch.put("active", false);
            patchSafely(subscription, patch);
            return;
        }
        patchStatus(subscription, status -> {
            status.put("consecutiveFailures", count);
            status.put("lastError", error);
        });
    }

    /** The wait before the retry after {@code failures} consecutive failures: 1 s, 2 s, 4 s, … up to 1 h. */
    static Duration backoff(int failures) {
        int shift = Math.min(Math.max(failures - 1, 0), 30);
        long millis = BASE_BACKOFF.toMillis() << shift;
        return Duration.ofMillis(Math.min(millis, MAX_BACKOFF.toMillis()));
    }

    /** What one type's watch read in one cycle: the changes read, and the revision up to which they are complete. */
    private record Drain(List<Event> events, long boundary, boolean capped) {}

    /**
     * Reads the changes of {@code type} after {@code since} until the watch reports a bookmark (every change up to its revision
     * was read), or until {@link #MAX_READ_PER_TYPE} changes were read.
     */
    private Drain drain(Resource subscription, String type, long since) throws InterruptedException {
        JsonNode body = subscription.body();
        WatchOptions options =
                new WatchOptions(subscription.plan(), type, false, true, text(body.path("labelSelector")), null, since);
        List<Event> events = new ArrayList<>();
        try (ApiWatch watch = api.watch(options)) {
            while (true) {
                WatchItem item = watch.next(IDLE);
                if (item instanceof WatchItem.Change change) {
                    events.add(change.event());
                    if (events.size() >= MAX_READ_PER_TYPE) {
                        return new Drain(events, change.event().version(), true);
                    }
                } else if (item instanceof WatchItem.Bookmark bookmark) {
                    return new Drain(events, bookmark.revision(), false);
                } else if (item instanceof WatchItem.Closed closed) {
                    throw new IllegalStateException("watch of " + type + " closed: " + closed.reason());
                }
            }
        }
    }

    /** The persisted cursor, or the subscription's own version (written at once) for a subscription never dispatched. */
    private long initialCursor(Resource subscription) {
        JsonNode revision = subscription.body().path("status").path("revision");
        if (revision.isIntegralNumber()) {
            return revision.asLong();
        }
        // written at once: a later edit of the subscription must not move the cursor past changes not yet delivered
        long version = subscription.version();
        patchStatus(subscription, status -> status.put("revision", version));
        return version;
    }

    private long currentRevision(String type) {
        ListResult page = api.list(ListOptions.everyPlan(type, PAGE_SIZE, null));
        return page.revision();
    }

    private void patchStatus(Resource subscription, Consumer<ObjectNode> fill) {
        ObjectNode patch = JSON.createObjectNode();
        fill.accept(patch.putObject("status"));
        patchSafely(subscription, patch);
    }

    private void patchSafely(Resource subscription, ObjectNode patch) {
        try {
            api.patch(ResourceKey.of(subscription), patch, null);
        } catch (ApiException e) {
            LOG.warn("webhook subscription {} could not be updated: {}", subscription.id(), e.getMessage());
        }
    }

    /** The delivered body: the change type, its version and key, and the document after the change (secret removed). */
    private static byte[] bodyOf(Event event) {
        ObjectNode node = JSON.createObjectNode();
        node.put("type", event.type().name());
        node.put("version", event.version());
        ObjectNode key = node.putObject("key");
        key.put("type", event.key().type());
        key.put("plan", event.key().plan());
        key.put("id", event.key().id());
        node.set("object", ResourceCodec.toNode(SecretFields.redact(event.object())));
        if (event.previousLabels() != null) {
            ObjectNode labels = node.putObject("previousLabels");
            event.previousLabels().forEach((name, value) -> labels.put(name, value));
        }
        return JSON.writeValueAsBytes(node);
    }

    private List<Resource> listAll() {
        List<Resource> out = new ArrayList<>();
        ListOptions first = ListOptions.everyPlan(WebhookSubscriptions.TYPE, PAGE_SIZE, null);
        String token = null;
        do {
            ListResult page = api.list(token == null ? first : first.withContinue(token));
            out.addAll(page.items());
            token = page.continueToken();
        } while (token != null);
        return out;
    }

    private static boolean isActive(JsonNode body) {
        JsonNode active = body.path("active");
        return !active.isBoolean() || active.asBoolean();
    }

    /** The subscribed types, without the subscription type itself (see the class comment). */
    static List<String> typesOf(JsonNode body) {
        List<String> types = new ArrayList<>();
        for (JsonNode type : body.path("types")) {
            String name = text(type);
            if (name != null && !name.equals(WebhookSubscriptions.TYPE)) {
                types.add(name);
            }
        }
        return types;
    }

    /** The subscribed events; all three when the subscription names none. */
    private static Set<EventType> eventsOf(JsonNode body) {
        JsonNode events = body.path("events");
        if (!events.isArray() || events.isEmpty()) {
            return EnumSet.allOf(EventType.class);
        }
        Set<EventType> out = EnumSet.noneOf(EventType.class);
        for (JsonNode event : events) {
            out.add(EventType.valueOf(event.asString()));
        }
        return out;
    }

    private static String secretOf(JsonNode body) {
        String secret = text(body.path(WebhookSubscriptions.SECRET_FIELD));
        return secret == null || secret.isEmpty() ? null : secret;
    }

    private static String text(JsonNode node) {
        return node.isString() ? node.asString() : null;
    }

    private static long longOf(JsonNode node, long fallback) {
        return node.isIntegralNumber() ? node.asLong() : fallback;
    }
}
