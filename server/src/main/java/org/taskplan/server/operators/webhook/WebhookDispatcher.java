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
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.Predicate;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.taskplan.server.core.ApiException;
import org.taskplan.server.core.ApiExceptions.ForbiddenException;
import org.taskplan.server.core.ApiExceptions.GoneException;
import org.taskplan.server.core.ApiExceptions.NotFoundException;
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
 *       that cursor is written at once. It is written once per batch of deliveries, and for a quiet subscription every
 *       minute or {@value #CHECKPOINT_REVISIONS} revisions, so the stored cursor stays within the retained history.
 *   <li>Isolation: each subscription is delivered on its own virtual thread, so a slow subscriber delays neither the others
 *       nor the renewal of the leader lease. A batch ends after 10 s; the next cycle continues it.
 *   <li>Types: a type the dispatcher may not watch, or that does not exist, is skipped and named in {@code status.typeError}.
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
 * election is given, and starts a cycle periodically.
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

    /** How long one watch is read in one cycle when changes never stop arriving. */
    static final Duration MAX_READ_TIME = Duration.ofSeconds(1);

    /** How long one subscription delivers before it saves its cursor and picks up the subscription's current settings. */
    static final Duration BATCH_TIME = Duration.ofSeconds(10);

    /** How often the cursor of a quiet subscription is saved. */
    static final Duration CHECKPOINT_PERIOD = Duration.ofMinutes(1);

    /** A quiet cursor this many revisions ahead of the stored one is saved without waiting for the period. */
    static final long CHECKPOINT_REVISIONS = 1000;

    /** How long {@link #close} waits for the running deliveries to stop. */
    private static final Duration CLOSE_WAIT = Duration.ofSeconds(5);

    private static final Logger LOG = LoggerFactory.getLogger(WebhookDispatcher.class);
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final int PAGE_SIZE = 500;

    private final ApiClient api;
    private final Clock clock;
    private final LeaderElection election;
    private final Duration period;
    private final WebhookSender sender;
    private final ScheduledExecutorService executor;
    private final ExecutorService workers = Executors.newVirtualThreadPerTaskExecutor();

    /** What is kept in memory per subscription; ids repeat in different plan trees, so the key has the plan. */
    private final Map<ResourceKey, State> states = new HashMap<>(); // guarded by this

    /** The subscriptions being delivered. */
    private final Map<ResourceKey, Future<Integer>> running = new HashMap<>(); // guarded by this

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
        workers.shutdownNow();
        try {
            if (workers.awaitTermination(CLOSE_WAIT.toMillis(), TimeUnit.MILLISECONDS)) {
                dropIdleStates();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** One leader step, then the start of a cycle when this replica leads; errors are logged and the next tick runs. */
    void tickSafely() {
        try {
            if (election == null || election.tick()) {
                startCycle();
            } else {
                // another replica moves the cursors now: read them again when leadership comes back
                dropIdleStates();
            }
        } catch (RuntimeException e) {
            LOG.warn("webhook cycle failed", e);
        }
    }

    /**
     * One dispatch cycle over a fresh list of the subscriptions, waiting for its deliveries.
     *
     * @return the number of changes delivered in this cycle
     */
    public int runCycle() {
        int delivered = 0;
        for (Future<Integer> dispatch : startCycle()) {
            try {
                delivered += dispatch.get();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            } catch (ExecutionException e) {
                throw new IllegalStateException("webhook dispatch failed", e.getCause());
            }
        }
        return delivered;
    }

    /** Starts the delivery of every active subscription that is not being delivered already. */
    private synchronized List<Future<Integer>> startCycle() {
        // taken before the list: a subscription whose delivery has ended is listed with all that the delivery wrote
        running.values().removeIf(Future::isDone);
        Set<ResourceKey> busy = new HashSet<>(running.keySet());
        Set<ResourceKey> active = new HashSet<>();
        List<Future<Integer>> started = new ArrayList<>();
        for (Resource subscription : listAll()) {
            if (!isActive(subscription.body())) {
                continue;
            }
            ResourceKey key = ResourceKey.of(subscription);
            active.add(key);
            if (busy.contains(key)) {
                continue;
            }
            State state = states.get(key);
            if (state == null || !state.created.equals(subscription.createdTime())) {
                if (state != null) {
                    state.closeWatches();
                }
                state = new State(subscription.createdTime());
                states.put(key, state);
            }
            State current = state;
            Future<Integer> dispatch = workers.submit(() -> dispatchSafely(subscription, current));
            running.put(key, dispatch);
            started.add(dispatch);
        }
        dropStates(key -> !active.contains(key));
        return started;
    }

    private synchronized void dropIdleStates() {
        running.values().removeIf(Future::isDone);
        dropStates(key -> true);
    }

    /** Forgets the selected subscriptions, but for those being delivered. */
    private synchronized void dropStates(Predicate<ResourceKey> selected) {
        states.entrySet().removeIf(entry -> {
            boolean drop = !running.containsKey(entry.getKey()) && selected.test(entry.getKey());
            if (drop) {
                entry.getValue().closeWatches();
            }
            return drop;
        });
    }

    private int dispatchSafely(Resource subscription, State state) {
        try {
            return dispatch(subscription, state);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (RuntimeException e) {
            // it is retried next cycle, from the cursor
            state.closeWatches();
            LOG.warn(
                    "webhook subscription {} could not be dispatched: {}",
                    ResourceKey.of(subscription),
                    e.getMessage());
        }
        return 0;
    }

    private int dispatch(Resource subscription, State state) throws InterruptedException {
        ResourceKey key = ResourceKey.of(subscription);
        JsonNode body = subscription.body();
        List<String> types = typesOf(body);
        if (types.isEmpty()) {
            return 0;
        }
        Instant now = clock.instant();
        if (state.retryAt != null && now.isBefore(state.retryAt)) {
            return 0;
        }

        int failures = (int) longOf(body.path("status").path("consecutiveFailures"), 0);
        if (failures >= MAX_FAILURES) {
            // active again after a disable: the user re-armed it, so the earlier failures no longer count
            failures = 0;
            patchStatus(subscription, status -> status.put("consecutiveFailures", 0));
        }

        if (!state.initialized) {
            initialize(subscription, state);
        }
        String selector = text(body.path("labelSelector"));
        if (!types.equals(state.types) || !Objects.equals(selector, state.selector)) {
            state.closeWatches();
            state.types = types;
            state.selector = selector;
        }

        // what was read and not delivered yet goes first
        long readBefore = state.boundary();
        if (state.pending.stream().noneMatch(event -> event.version() <= readBefore)) {
            try {
                read(subscription, state);
            } catch (GoneException gone) {
                // the changes after the cursor are no longer retained: they are lost, so resume from the current
                // revision
                long revision = currentRevision();
                LOG.warn(
                        "webhook subscription {}: changes before revision {} are no longer retained; resuming from it",
                        key,
                        revision);
                state.closeWatches();
                state.cursor = revision;
                save(subscription, state, false);
                return 0;
            }
        }

        long boundary = state.boundary();
        Set<EventType> wanted = eventsOf(body);
        List<Event> due = state.pending.stream()
                .filter(event -> event.version() <= boundary)
                .sorted(Comparator.comparingLong(Event::version))
                .toList();

        String url = body.path("url").asString();
        String secret = secretOf(body);
        long deadline = System.nanoTime() + BATCH_TIME.toNanos();
        int delivered = 0;
        boolean stopped = false;
        for (Event event : due) {
            if (election != null && !election.isLeading()) {
                return delivered;
            }
            if (System.nanoTime() - deadline >= 0) {
                stopped = true;
                break;
            }
            if (wanted.contains(event.type())) {
                try {
                    sender.send(key.toString(), url, secret, event, bodyOf(event));
                } catch (IOException e) {
                    if (Thread.currentThread().isInterrupted()) {
                        return delivered; // shutting down, not a failure of the subscriber
                    }
                    // read again from the cursor after the backoff
                    state.closeWatches();
                    recordFailure(subscription, state, e, failures + 1, now);
                    return delivered;
                }
                delivered++;
                failures = 0;
                state.retryAt = null;
            }
            state.cursor = event.version();
        }
        long sentUpTo = state.cursor;
        state.pending.removeIf(event -> event.version() <= sentUpTo);
        // every matching change up to the boundary has been delivered, so the cursor moves there
        if (!stopped) {
            state.cursor = Math.max(state.cursor, boundary);
        }
        if (delivered > 0) {
            save(subscription, state, true);
        } else if (state.cursor > state.saved && (state.capped || checkpointDue(state, now))) {
            save(subscription, state, false);
        }
        return delivered;
    }

    private static boolean checkpointDue(State state, Instant now) {
        return state.savedAt == null
                || !now.isBefore(state.savedAt.plus(CHECKPOINT_PERIOD))
                || state.cursor - state.saved >= CHECKPOINT_REVISIONS;
    }

    /**
     * Reads the new changes of every type from its watch, which stays open between cycles. A type that cannot be watched is
     * skipped and named in the status.
     */
    private void read(Resource subscription, State state) throws InterruptedException {
        List<String> errors = new ArrayList<>();
        state.capped = false;
        for (String type : state.types) {
            TypeWatch watch = state.watches.get(type);
            if (watch == null) {
                try {
                    watch = new TypeWatch(
                            api.watch(new WatchOptions(
                                    subscription.plan(), type, false, true, state.selector, null, state.cursor)),
                            state.cursor);
                } catch (ForbiddenException | NotFoundException refused) {
                    errors.add(type + ": " + refused.getMessage());
                    continue;
                }
                state.watches.put(type, watch);
            }
            state.capped |= drain(type, watch, state.pending);
        }
        reportTypeErrors(subscription, errors.isEmpty() ? null : String.join("; ", errors));
    }

    private void recordFailure(Resource subscription, State state, IOException cause, int count, Instant now) {
        ResourceKey key = ResourceKey.of(subscription);
        Duration delay = backoff(count);
        state.retryAt = now.plus(delay);
        String error = String.valueOf(cause.getMessage());
        LOG.warn(
                "webhook delivery for subscription {} failed ({} in a row, retry in {}): {}", key, count, delay, error);
        long cursor = state.cursor;
        boolean written = patchStatus(subscription, status -> {
            status.put("revision", cursor);
            status.put("consecutiveFailures", count);
            status.put("lastError", error);
        });
        if (written) {
            state.saved = cursor;
            state.savedAt = now;
        }
        if (count >= MAX_FAILURES) {
            LOG.warn("webhook subscription {} disabled after {} consecutive failures", key, count);
            ObjectNode patch = JSON.createObjectNode();
            patch.put("active", false);
            patchSafely(subscription, patch);
        }
    }

    /** Writes the cursor into the subscription; after a delivery also that there is no failure in a row. */
    private void save(Resource subscription, State state, boolean delivered) {
        long cursor = state.cursor;
        boolean written = patchStatus(subscription, status -> {
            status.put("revision", cursor);
            if (delivered) {
                status.put("consecutiveFailures", 0);
            }
        });
        if (written) {
            state.saved = cursor;
            state.savedAt = clock.instant();
        }
    }

    /** Sets or clears {@code status.typeError}, only when it changes. */
    private void reportTypeErrors(Resource subscription, String error) {
        if (Objects.equals(error, text(subscription.body().path("status").path("typeError")))) {
            return;
        }
        if (error != null) {
            LOG.warn("webhook subscription {}: types not delivered: {}", ResourceKey.of(subscription), error);
        }
        patchStatus(subscription, status -> status.put("typeError", error)); // null removes it
    }

    /** The wait before the retry after {@code failures} consecutive failures: 1 s, 2 s, 4 s, … up to 1 h. */
    static Duration backoff(int failures) {
        int shift = Math.min(Math.max(failures - 1, 0), 30);
        long millis = BASE_BACKOFF.toMillis() << shift;
        return Duration.ofMillis(Math.min(millis, MAX_BACKOFF.toMillis()));
    }

    /**
     * Reads the changes of {@code type} into {@code into} until the watch reports a bookmark (every change up to its revision
     * was read), or until {@link #MAX_READ_PER_TYPE} changes or {@link #MAX_READ_TIME}.
     *
     * @return whether more changes may be waiting
     */
    private static boolean drain(String type, TypeWatch watch, List<Event> into) throws InterruptedException {
        long deadline = System.nanoTime() + MAX_READ_TIME.toNanos();
        int read = 0;
        while (true) {
            WatchItem item = watch.watch.next(IDLE);
            if (item instanceof WatchItem.Change change) {
                into.add(change.event());
                watch.readUpTo = change.event().version();
                if (++read >= MAX_READ_PER_TYPE || System.nanoTime() - deadline >= 0) {
                    return true;
                }
            } else if (item instanceof WatchItem.Bookmark bookmark) {
                watch.readUpTo = Math.max(watch.readUpTo, bookmark.revision());
                return false;
            } else if (item instanceof WatchItem.Closed closed) {
                throw new IllegalStateException("watch of " + type + " closed: " + closed.reason());
            }
        }
    }

    /** The persisted cursor, or the subscription's own version (written at once) for a subscription never dispatched. */
    private void initialize(Resource subscription, State state) {
        JsonNode revision = subscription.body().path("status").path("revision");
        state.initialized = true;
        if (revision.isIntegralNumber()) {
            state.cursor = revision.asLong();
            state.saved = state.cursor;
            return;
        }
        // written at once: a later edit of the subscription must not move the cursor past changes not yet delivered
        state.cursor = subscription.version();
        save(subscription, state, false);
    }

    private long currentRevision() {
        ListResult page = api.list(ListOptions.everyPlan(WebhookSubscriptions.TYPE, 1, null));
        return page.revision();
    }

    private boolean patchStatus(Resource subscription, Consumer<ObjectNode> fill) {
        ObjectNode patch = JSON.createObjectNode();
        fill.accept(patch.putObject("status"));
        return patchSafely(subscription, patch);
    }

    private boolean patchSafely(Resource subscription, ObjectNode patch) {
        try {
            api.patch(ResourceKey.of(subscription), patch, null);
            return true;
        } catch (ApiException e) {
            LOG.warn("webhook subscription {} could not be updated: {}", ResourceKey.of(subscription), e.getMessage());
            return false;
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

    /** The open watch of one type, and the revision up to which its changes have been read. */
    private static final class TypeWatch {
        private final ApiWatch watch;
        private long readUpTo;

        TypeWatch(ApiWatch watch, long since) {
            this.watch = watch;
            this.readUpTo = since;
        }
    }

    /** The memory of one subscription; used by one delivery at a time. */
    private static final class State {
        /** Tells a subscription from a deleted and re-created one of the same key. */
        private final Instant created;

        private final Map<String, TypeWatch> watches = new HashMap<>();

        /** Changes read from the watches and not delivered yet. */
        private final List<Event> pending = new ArrayList<>();

        private List<String> types = List.of();
        private String selector;
        private boolean capped;
        private boolean initialized;

        /** Every matching change up to it has been delivered. */
        private long cursor;

        /** The cursor as stored in the subscription. */
        private long saved;

        /** When this instance last stored the cursor. */
        private Instant savedAt;

        /** Earliest time of the next attempt, after a failure. */
        private Instant retryAt;

        State(Instant created) {
            this.created = created;
        }

        /** Every change up to this revision has been read from all watches. */
        long boundary() {
            return watches.values().stream()
                    .mapToLong(watch -> watch.readUpTo)
                    .min()
                    .orElse(cursor);
        }

        /** Closes the watches and forgets what they read: they reopen from the cursor. */
        void closeWatches() {
            watches.values().forEach(watch -> watch.watch.close());
            watches.clear();
            pending.clear();
        }
    }
}
