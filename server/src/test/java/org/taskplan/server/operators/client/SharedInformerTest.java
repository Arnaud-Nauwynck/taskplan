package org.taskplan.server.operators.client;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse;
import java.net.http.HttpResponse.BodyHandlers;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.taskplan.server.TestDataDir;
import org.taskplan.server.api.ResourceController;
import org.taskplan.server.core.ApiExceptions.ForbiddenException;
import org.taskplan.server.core.ApiExceptions.GoneException;
import org.taskplan.server.core.ApiExceptions.NotFoundException;
import org.taskplan.server.core.ListQuery;
import org.taskplan.server.core.ListResult;
import org.taskplan.server.core.Plans;
import org.taskplan.server.core.Resource;
import org.taskplan.server.core.ResourceKey;
import org.taskplan.server.core.ResourceStore;
import org.taskplan.server.core.TypeCatalog;
import org.taskplan.server.operators.client.ApiClient.ApiWatch;
import org.taskplan.server.operators.client.ApiClient.ListOptions;
import org.taskplan.server.operators.client.ApiClient.WatchOptions;
import org.taskplan.server.operators.client.SharedInformer.EventHandler;
import org.taskplan.server.operators.client.SharedInformer.Settings;
import org.taskplan.server.security.Authorizer;
import org.taskplan.server.security.Principal;
import org.taskplan.server.watch.WatchHub;
import org.taskplan.server.watch.WatchItem;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * The informer against the real in-process client and store: its cache equals the store after random writes, it survives
 * forced watch disconnects and Gone (relist) without missing updates, and an operator without a binding is refused.
 */
@SpringBootTest(webEnvironment = WebEnvironment.RANDOM_PORT)
class SharedInformerTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    /** Runs as the break-glass admin: role-binding subjects cannot be {@code system} (see role-binding.json). */
    private static final Principal OPERATOR = Principal.user(Authorizer.BREAK_GLASS_ADMIN);

    /** Each test works in a plan of its own: the context and its store are shared between the tests. */
    private String plan;

    private static final String TYPE = "informer-note";
    private static final Settings FAST = new Settings(Duration.ofMillis(50), null, Duration.ofMillis(20));

    @DynamicPropertySource
    static void dataDir(DynamicPropertyRegistry registry) {
        TestDataDir.register(registry);
    }

    @LocalServerPort
    int port;

    @Autowired
    ResourceController controller;

    @Autowired
    WatchHub hub;

    @Autowired
    Authorizer authorizer;

    @Autowired
    TypeCatalog types;

    @Autowired
    Plans plans;

    @Autowired
    ResourceStore store;

    private final HttpClient http = HttpClient.newHttpClient();

    /** The client under test: in-process here, HTTP in {@link HttpSharedInformerTest}. */
    protected ApiClient client;

    @BeforeEach
    void setUp() throws IOException, InterruptedException {
        plan = "informer-" + UUID.randomUUID().toString().substring(0, 8);
        ensure("POST", "/api/v1/plans", "{\"id\":\"" + plan + "\"}");
        ensure(
                "POST",
                "/api/v1/plans/root/type",
                "{\"id\":\"" + TYPE + "\",\"idStrategy\":\"name\",\"scope\":\"plan\"}");
        client = operatorClient(OPERATOR);
    }

    /** The operator's client for {@code principal}; the HTTP variant overrides it. */
    protected ApiClient operatorClient(Principal principal) {
        return operator(principal);
    }

    private InProcessApiClient operator(Principal principal) {
        return new InProcessApiClient(controller, hub, authorizer, types, plans, principal);
    }

    /** Creates the object unless it exists: the context is shared between tests. */
    private void ensure(String method, String path, String body) throws IOException, InterruptedException {
        HttpResponse<String> response = http.send(
                HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                        .method(method, BodyPublishers.ofString(body))
                        .header("Authorization", "Bearer " + TestDataDir.ADMIN_TOKEN)
                        .header("Content-Type", "application/json")
                        .build(),
                BodyHandlers.ofString());
        assertThat(response.statusCode()).isIn(201, 409);
    }

    private ListOptions notes() {
        return new ListOptions(plan, TYPE, false, false, null, null, 500, null);
    }

    private SharedInformer<Resource> informer(Settings settings, ApiClient apiClient) {
        return informer(settings, apiClient, notes());
    }

    private static SharedInformer<Resource> informer(Settings settings, ApiClient apiClient, ListOptions options) {
        return new SharedInformer<>(apiClient, options, resource -> resource, settings);
    }

    @Test
    void cacheEqualsStoreAfterRandomWrites() {
        SharedInformer<Resource> informer = informer(FAST, client);
        informer.addIndexer("color", r -> List.of(r.labels().getOrDefault("color", "none")));
        informer.start();
        awaitUntil(informer::hasSynced);

        Random random = new Random(42);
        randomWrites(client, random, 300);

        assertCacheEqualsStore(informer);
        informer.close();
    }

    @Test
    void survivesForcedDisconnectsAndGoneWithoutMissingUpdates() {
        FlakyClient flaky = new FlakyClient(client, 7, 3);
        SharedInformer<Resource> informer = informer(FAST, flaky);
        informer.addIndexer("color", r -> List.of(r.labels().getOrDefault("color", "none")));
        informer.start();
        awaitUntil(informer::hasSynced);

        randomWrites(client, new Random(7), 300);

        assertCacheEqualsStore(informer);
        assertThat(flaky.forcedCloses.get()).isPositive();
        assertThat(flaky.lists.get()).isGreaterThan(1);
        informer.close();
    }

    @Test
    void randomWatchFaultsConvergeAndTheHandlerEndsWithTheFinalState() {
        LevelHandler handler = new LevelHandler();
        FaultyClient faulty = new FaultyClient(client, new Random(2024));
        SharedInformer<Resource> informer = informer(FAST, faulty);
        informer.addHandler(handler);
        informer.addIndexer("color", r -> List.of(r.labels().getOrDefault("color", "none")));
        informer.start();
        awaitUntil(informer::hasSynced);

        randomWrites(client, new Random(11), 300);

        assertCacheEqualsStore(informer);
        Map<String, Long> finalVersions = new HashMap<>();
        for (Resource resource : store.list(new ListQuery(TYPE, Set.of(plan), false, null, null, 0, null))
                .items()) {
            finalVersions.put(resource.id(), resource.version());
        }
        awaitUntil(() -> handler.seen.equals(finalVersions));
        assertThat(faulty.cuts.get() + faulty.breaks.get() + faulty.gones.get()).isPositive();
        assertThat(faulty.lists.get()).isGreaterThan(1);
        informer.close();
    }

    @Test
    void relistsAfterGoneAndReportsObjectsDeletedInTheGap() {
        CountingHandler handler = new CountingHandler();
        FlakyClient flaky = new FlakyClient(client, 0, 0);
        SharedInformer<Resource> informer = informer(FAST, flaky);
        informer.addHandler(handler);
        informer.addIndexer("color", r -> List.of(r.labels().getOrDefault("color", "none")));
        client.create(plan, TYPE, note("gap-a", "red"));
        client.create(plan, TYPE, note("gap-b", "red"));
        informer.start();
        awaitUntil(informer::hasSynced);

        flaky.forceGone.set(true);
        client.delete(new ResourceKey(TYPE, plan, "gap-a"), null);
        client.create(plan, TYPE, note("gap-c", "blue"));
        client.patch(new ResourceKey(TYPE, plan, "gap-b"), patchLabels("green"), null);

        assertCacheEqualsStore(informer);
        assertThat(handler.deleted).contains("gap-a");
        assertThat(handler.added).contains("gap-c");
        assertThat(flaky.lists.get()).isGreaterThan(1);
        informer.close();
    }

    @Test
    void indexerFindsObjectsByValueAndFollowsChanges() {
        SharedInformer<Resource> informer = informer(FAST, client);
        informer.addIndexer("color", r -> List.of(r.labels().getOrDefault("color", "none")));
        client.create(plan, TYPE, note("idx-a", "red"));
        informer.start();
        awaitUntil(informer::hasSynced);
        client.create(plan, TYPE, note("idx-b", "red"));
        client.patch(new ResourceKey(TYPE, plan, "idx-a"), patchLabels("blue"), null);
        awaitUntil(() -> informer.byIndex("color", "red").size() == 1
                && informer.byIndex("color", "blue").size() == 1);
        assertThat(informer.byIndex("color", "red").stream().map(Resource::id).toList())
                .containsExactly("idx-b");
        assertThat(informer.byIndex("color", "blue").stream().map(Resource::id).toList())
                .containsExactly("idx-a");
        informer.close();
    }

    @Test
    void writesAreAdmittedAndAuthorizedForTheOperatorPrincipal() {
        InProcessApiClient unbound = operator(Principal.system("no-binding"));
        assertThatThrownBy(() -> unbound.create(plan, TYPE, note("refused", "red")))
                .isInstanceOf(ForbiddenException.class);
        assertThatThrownBy(() -> client.get(new ResourceKey(TYPE, plan, "missing")))
                .isInstanceOf(NotFoundException.class);
    }

    /**
     * A subtree informer on the root sees the objects of sub-plans, in its initial list and in its watch; an inherited one on
     * the same root sees the root's own objects only.
     */
    @Test
    void subtreeInformerSeesObjectsOfSubPlansInListAndWatch() throws IOException, InterruptedException {
        String child = "root." + plan;
        ensure("POST", "/api/v1/plans", "{\"id\":\"" + child + "\"}");
        client.create(child, TYPE, note("subtree-before-" + plan, "red"));
        client.create(TypeCatalog.ROOT_PLAN, TYPE, note("subtree-root-" + plan, "red"));

        SharedInformer<Resource> subtree = informer(
                FAST, client, new ListOptions(TypeCatalog.ROOT_PLAN, TYPE, false, true, null, null, 500, null));
        SharedInformer<Resource> inherited = informer(
                FAST, client, new ListOptions(TypeCatalog.ROOT_PLAN, TYPE, true, false, null, null, 500, null));
        subtree.start();
        inherited.start();
        awaitUntil(() -> subtree.hasSynced() && inherited.hasSynced());

        assertThat(ids(subtree)).contains("subtree-before-" + plan, "subtree-root-" + plan);
        assertThat(ids(inherited)).contains("subtree-root-" + plan);

        client.create(child, TYPE, note("subtree-after-" + plan, "blue"));
        awaitUntil(() -> ids(subtree).contains("subtree-after-" + plan));
        assertThat(ids(inherited)).doesNotContain("subtree-after-" + plan, "subtree-before-" + plan);
        subtree.close();
        inherited.close();
    }

    /**
     * An every-plan informer sees the objects of separate top-level plan trees and their sub-plans, in its paged initial
     * list and in its watch.
     */
    @Test
    void everyPlanInformerSeesEveryPlanTreeInListAndWatch() throws IOException, InterruptedException {
        String child = plan + ".sub";
        String other = plan + "-other";
        ensure("POST", "/api/v1/plans", "{\"id\":\"" + child + "\"}");
        ensure("POST", "/api/v1/plans", "{\"id\":\"" + other + "\"}");
        client.create(plan, TYPE, note("every-top-" + plan, "red"));
        client.create(child, TYPE, note("every-sub-" + plan, "red"));
        client.create(other, TYPE, note("every-other-" + plan, "red"));

        // a page of two, so the three objects (and those of other tests) need several pages
        SharedInformer<Resource> informer = informer(FAST, client, ListOptions.everyPlan(TYPE, 2, null));
        informer.start();
        awaitUntil(informer::hasSynced);
        // ids repeat across plan trees, so objects are told apart by their keys
        ResourceKey sub = new ResourceKey(TYPE, child, "every-sub-" + plan);
        assertThat(keys(informer))
                .contains(
                        new ResourceKey(TYPE, plan, "every-top-" + plan),
                        sub,
                        new ResourceKey(TYPE, other, "every-other-" + plan))
                .doesNotHaveDuplicates();

        client.create(other, TYPE, note("every-after-" + plan, "blue"));
        awaitUntil(() -> keys(informer).contains(new ResourceKey(TYPE, other, "every-after-" + plan)));
        client.delete(sub, null);
        awaitUntil(() -> !keys(informer).contains(sub));
        informer.close();
    }

    private static List<ResourceKey> keys(SharedInformer<Resource> informer) {
        return informer.list().stream().map(ResourceKey::of).toList();
    }

    private static List<String> ids(SharedInformer<Resource> informer) {
        return informer.list().stream().map(Resource::id).toList();
    }

    /** Random creates, patches and deletes on the notes of the plan. */
    private void randomWrites(ApiClient api, Random random, int operations) {
        List<String> live = new ArrayList<>();
        String[] colors = {"red", "green", "blue"};
        int created = 0;
        for (int i = 0; i < operations; i++) {
            int roll = random.nextInt(10);
            if (live.isEmpty() || roll < 4) {
                String id = "n" + created++;
                api.create(plan, TYPE, note(id, colors[random.nextInt(colors.length)]));
                live.add(id);
            } else if (roll < 8) {
                String id = live.get(random.nextInt(live.size()));
                api.patch(new ResourceKey(TYPE, plan, id), patchLabels(colors[random.nextInt(colors.length)]), null);
            } else {
                String id = live.remove(random.nextInt(live.size()));
                api.delete(new ResourceKey(TYPE, plan, id), null);
            }
        }
    }

    private void assertCacheEqualsStore(SharedInformer<Resource> informer) {
        long target = store.currentRevision();
        awaitUntil(() -> informer.lastVersion() >= target);
        Map<ResourceKey, Long> expected = new HashMap<>();
        for (Resource resource : store.list(new ListQuery(TYPE, Set.of(plan), false, null, null, 0, null))
                .items()) {
            expected.put(ResourceKey.of(resource), resource.version());
        }
        Map<ResourceKey, Long> actual = new HashMap<>();
        for (Resource resource : informer.list()) {
            actual.put(ResourceKey.of(resource), resource.version());
        }
        assertThat(actual).isEqualTo(expected);
        Map<String, Long> perColor = new HashMap<>();
        for (ResourceKey key : expected.keySet()) {
            String color = store.get(key).orElseThrow().labels().getOrDefault("color", "none");
            perColor.merge(color, 1L, Long::sum);
        }
        for (String color : Set.of("red", "green", "blue")) {
            assertThat(informer.byIndex("color", color))
                    .hasSize(perColor.getOrDefault(color, 0L).intValue());
        }
    }

    private static void awaitUntil(BooleanSupplier condition) {
        long deadline = System.nanoTime() + Duration.ofSeconds(20).toNanos();
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline) {
                throw new AssertionError("condition not reached within 20 s");
            }
            try {
                Thread.sleep(10);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AssertionError("interrupted while waiting", e);
            }
        }
    }

    private static ObjectNode note(String id, String color) {
        ObjectNode body = JSON.createObjectNode();
        body.put("id", id);
        body.putObject("labels").put("color", color);
        body.put("title", "note " + id);
        return body;
    }

    private static ObjectNode patchLabels(String color) {
        ObjectNode patch = JSON.createObjectNode();
        patch.putObject("labels").put("color", color);
        return patch;
    }

    /**
     * Delegating client that injects faults. Each watch is closed after {@code itemsPerWatch} items (0: never), every
     * {@code goneEveryWatches}-th watch call answers Gone (0: never), and an armed {@link #forceGone} closes the current
     * watch and makes the next watch call answer Gone once. Counts lists and forced closes.
     */
    static final class FlakyClient implements ApiClient {
        private final ApiClient delegate;
        private final int itemsPerWatch;
        private final int goneEveryWatches;
        private final AtomicInteger watchCalls = new AtomicInteger();
        final AtomicBoolean forceGone = new AtomicBoolean();
        final AtomicInteger forcedCloses = new AtomicInteger();
        final AtomicInteger lists = new AtomicInteger();

        FlakyClient(ApiClient delegate, int itemsPerWatch, int goneEveryWatches) {
            this.delegate = delegate;
            this.itemsPerWatch = itemsPerWatch;
            this.goneEveryWatches = goneEveryWatches;
        }

        @Override
        public Resource get(ResourceKey key) {
            return delegate.get(key);
        }

        @Override
        public ListResult list(ListOptions options) {
            lists.incrementAndGet();
            return delegate.list(options);
        }

        @Override
        public Resource create(String plan, String type, ObjectNode body) {
            return delegate.create(plan, type, body);
        }

        @Override
        public Resource patch(ResourceKey key, ObjectNode patch, Long expectedVersion) {
            return delegate.patch(key, patch, expectedVersion);
        }

        @Override
        public Resource delete(ResourceKey key, Long expectedVersion) {
            return delegate.delete(key, expectedVersion);
        }

        @Override
        public ApiWatch watch(WatchOptions options) {
            int call = watchCalls.incrementAndGet();
            if (forceGone.compareAndSet(true, false) || (goneEveryWatches > 0 && call % goneEveryWatches == 0)) {
                throw new GoneException("forced by the test");
            }
            ApiWatch inner = delegate.watch(options);
            return new ApiWatch() {
                private int remaining = itemsPerWatch;

                @Override
                public WatchItem next(Duration idle) throws InterruptedException {
                    if (forceGone.get() || (itemsPerWatch > 0 && remaining-- <= 0)) {
                        forcedCloses.incrementAndGet();
                        return new WatchItem.Closed("forced disconnect", options.sinceVersion());
                    }
                    return inner.next(idle);
                }

                @Override
                public void close() {
                    inner.close();
                }
            };
        }
    }

    /**
     * Delegating client with seeded watch faults, drawn per call from {@code random}: a watch is refused with Gone now and
     * then (a compaction), and its items are delayed, cut short (the watch ends) or broken (the stream fails, as a truncated
     * line would). Counts lists, cuts, broken streams and refusals.
     */
    static final class FaultyClient implements ApiClient {
        private final ApiClient delegate;
        private final Random random;
        final AtomicInteger lists = new AtomicInteger();
        final AtomicInteger cuts = new AtomicInteger();
        final AtomicInteger breaks = new AtomicInteger();
        final AtomicInteger gones = new AtomicInteger();

        FaultyClient(ApiClient delegate, Random random) {
            this.delegate = delegate;
            this.random = random;
        }

        @Override
        public Resource get(ResourceKey key) {
            return delegate.get(key);
        }

        @Override
        public ListResult list(ListOptions options) {
            lists.incrementAndGet();
            return delegate.list(options);
        }

        @Override
        public Resource create(String plan, String type, ObjectNode body) {
            return delegate.create(plan, type, body);
        }

        @Override
        public Resource patch(ResourceKey key, ObjectNode patch, Long expectedVersion) {
            return delegate.patch(key, patch, expectedVersion);
        }

        @Override
        public Resource delete(ResourceKey key, Long expectedVersion) {
            return delegate.delete(key, expectedVersion);
        }

        @Override
        public ApiWatch watch(WatchOptions options) {
            if (random.nextInt(4) == 0) {
                gones.incrementAndGet();
                throw new GoneException("random compaction");
            }
            ApiWatch inner = delegate.watch(options);
            return new ApiWatch() {
                @Override
                public WatchItem next(Duration idle) throws InterruptedException {
                    int roll = random.nextInt(100);
                    if (roll < 2) {
                        cuts.incrementAndGet();
                        return new WatchItem.Closed("random cut", options.sinceVersion());
                    }
                    if (roll < 4) {
                        breaks.incrementAndGet();
                        throw new IllegalStateException("truncated watch line");
                    }
                    if (roll < 15) {
                        Thread.sleep(random.nextInt(20));
                    }
                    return inner.next(idle);
                }

                @Override
                public void close() {
                    inner.close();
                }
            };
        }
    }

    /** Keeps, from the callbacks alone, the version each object was last reported at. */
    static final class LevelHandler implements EventHandler<Resource> {
        final Map<String, Long> seen = new ConcurrentHashMap<>();

        @Override
        public void onAdd(Resource object) {
            seen.put(object.id(), object.version());
        }

        @Override
        public void onUpdate(Resource oldObject, Resource newObject) {
            seen.put(newObject.id(), newObject.version());
        }

        @Override
        public void onDelete(Resource lastObject) {
            seen.remove(lastObject.id());
        }
    }

    /** Records the names of the objects the informer reported as added and deleted. */
    static final class CountingHandler implements EventHandler<Resource> {
        final List<String> added = new CopyOnWriteArrayList<>();
        final List<String> deleted = new CopyOnWriteArrayList<>();

        @Override
        public void onAdd(Resource object) {
            added.add(object.id());
        }

        @Override
        public void onDelete(Resource lastObject) {
            deleted.add(lastObject.id());
        }
    }
}
