package org.taskplan.client.informer;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.http.HttpClient;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.taskplan.client.api.ApiClient.ListOptions;
import org.taskplan.client.http.HttpApiClient;
import org.taskplan.client.model.Resource;
import org.taskplan.client.testsupport.FakeTaskplanServer;
import tools.jackson.databind.node.ObjectNode;

class SharedInformerTest {

    private static final String PLAN = "root";
    private static final String TYPE = "task";

    private static final SharedInformer.Settings FAST =
            new SharedInformer.Settings(Duration.ofMillis(50), null, Duration.ofMillis(5), Duration.ofMillis(50));

    private FakeTaskplanServer server;
    private HttpClient http;
    private HttpApiClient client;
    private final List<SharedInformer<Resource>> informers = new ArrayList<>();

    @BeforeEach
    void setUp() throws Exception {
        server = new FakeTaskplanServer();
        http = HttpClient.newHttpClient();
        client = HttpApiClient.builder(server.url()).httpClient(http).build();
    }

    @AfterEach
    void tearDown() {
        informers.forEach(SharedInformer::close);
        // Not client.close() alone: it waits for every open response, so a leaked watch would hang the build.
        http.shutdownNow();
        client.close();
        server.close();
    }

    private SharedInformer<Resource> informer(SharedInformer.EventHandler<Resource> handler) {
        SharedInformer<Resource> informer =
                new SharedInformer<>(client, ListOptions.of(PLAN, TYPE), resource -> resource, FAST);
        informer.addHandler(handler);
        informers.add(informer);
        return informer;
    }

    @Test
    void cacheConvergesToTheStoreAfterRandomWritesDisconnectsAndCompaction() {
        server.put(PLAN, TYPE, "t0", "initial");
        SharedInformer<Resource> informer = informer(new SharedInformer.EventHandler<>() {});
        informer.start();
        awaitTrue(informer::hasSynced);

        Random random = new Random(42);
        for (int step = 1; step <= 400; step++) {
            String id = "t" + random.nextInt(25);
            if (random.nextInt(4) == 0) {
                server.delete(PLAN, TYPE, id);
            } else {
                server.put(PLAN, TYPE, id, "title " + step);
            }
            if (step % 37 == 0) {
                server.dropWatches();
            }
            if (step % 113 == 0) {
                server.compact();
            }
        }

        Map<String, ObjectNode> expected = server.snapshot(PLAN, TYPE);
        awaitTrue(() -> sameAsStore(informer, expected));
        assertThat(informer.list()).hasSize(expected.size());
    }

    @Test
    void aDroppedWatchResumesFromTheLastVersionWithoutListingAgain() {
        server.put(PLAN, TYPE, "a", "one");
        server.put(PLAN, TYPE, "b", "two");
        SharedInformer<Resource> informer = informer(new SharedInformer.EventHandler<>() {});
        informer.start();
        awaitTrue(informer::hasSynced);
        int lists = server.listRequests();

        server.put(PLAN, TYPE, "c", "three");
        server.dropWatches();
        server.put(PLAN, TYPE, "d", "four");

        awaitTrue(() -> informer.get(PLAN, "d").isPresent());
        assertThat(informer.get(PLAN, "c")).isPresent();
        assertThat(server.listRequests()).isEqualTo(lists);
        assertThat(informer.lastVersion()).isEqualTo(server.version());
    }

    @Test
    void goneRelistsAndReportsTheDeletesMissedInTheGap() {
        server.put(PLAN, TYPE, "a", "one");
        server.put(PLAN, TYPE, "b", "two");
        List<String> deleted = new CopyOnWriteArrayList<>();
        SharedInformer<Resource> informer = informer(new SharedInformer.EventHandler<>() {
            @Override
            public void onDelete(Resource lastObject) {
                deleted.add(lastObject.id());
            }
        });
        informer.start();
        awaitTrue(informer::hasSynced);
        int lists = server.listRequests();

        // The informer's watch is dropped and the events it would resume from are compacted before it comes back.
        server.dropWatches();
        server.delete(PLAN, TYPE, "a");
        server.put(PLAN, TYPE, "c", "three");
        server.compact();

        awaitTrue(() ->
                informer.get(PLAN, "c").isPresent() && informer.get(PLAN, "a").isEmpty());
        assertThat(informer.get(PLAN, "b")).isPresent();
        assertThat(deleted).contains("a");
        assertThat(server.listRequests()).isGreaterThan(lists);
    }

    @Test
    void indexesFollowTheChanges() {
        SharedInformer<Resource> informer =
                new SharedInformer<>(client, ListOptions.of(PLAN, TYPE), resource -> resource, FAST);
        informers.add(informer);
        informer.addIndexer(
                "title", r -> List.of(String.valueOf(r.additionalProperties().get("title"))));
        server.put(PLAN, TYPE, "a", "red");
        server.put(PLAN, TYPE, "b", "red");
        informer.start();
        awaitTrue(informer::hasSynced);
        assertThat(informer.byIndex("title", "red")).hasSize(2);

        server.put(PLAN, TYPE, "a", "blue");
        server.delete(PLAN, TYPE, "b");

        awaitTrue(() -> informer.byIndex("title", "red").isEmpty());
        assertThat(informer.byIndex("title", "blue")).hasSize(1);
    }

    @Test
    void closeEndsTheWatchConnectionAndNoHandlerRunsAfterwards() {
        server.put(PLAN, TYPE, "a", "one");
        List<String> seen = new CopyOnWriteArrayList<>();
        SharedInformer<Resource> informer = informer(new SharedInformer.EventHandler<>() {
            @Override
            public void onAdd(Resource object) {
                seen.add(object.id());
            }

            @Override
            public void onUpdate(Resource oldObject, Resource newObject) {
                seen.add(newObject.id());
            }
        });
        informer.start();
        awaitTrue(() -> server.openWatches() == 1);

        informer.close();
        int calls = seen.size();
        server.put(PLAN, TYPE, "b", "two");

        awaitTrue(() -> server.openWatches() == 0);
        assertThat(seen).hasSize(calls);
        informer.close(); // harmless the second time
    }

    /** An interrupt that arrives while the watch is being opened must not leave its response stream open. */
    @Test
    void closingAtAnyMomentLeavesNoWatchOpen() {
        server.put(PLAN, TYPE, "a", "one");
        Random random = new Random(7);
        for (int i = 0; i < 100; i++) {
            SharedInformer<Resource> informer = informer(new SharedInformer.EventHandler<>() {});
            informer.start();
            if (random.nextBoolean()) {
                awaitTrue(informer::hasSynced);
            }
            LockSupport.parkNanos(random.nextInt(4_000_000));

            informer.close();

            awaitTrue(() -> server.openWatches() == 0);
        }
    }

    private static boolean sameAsStore(SharedInformer<Resource> informer, Map<String, ObjectNode> expected) {
        if (informer.list().size() != expected.size()) {
            return false;
        }
        for (Map.Entry<String, ObjectNode> entry : expected.entrySet()) {
            Resource cached = informer.get(PLAN, entry.getKey()).orElse(null);
            if (cached == null
                    || cached.version() != entry.getValue().path("version").longValue()
                    || !String.valueOf(cached.additionalProperties().get("title"))
                            .equals(entry.getValue().path("title").stringValue())) {
                return false;
            }
        }
        return true;
    }

    private static void awaitTrue(BooleanSupplier condition) {
        long deadline = System.nanoTime() + Duration.ofSeconds(15).toNanos();
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline) {
                throw new AssertionError("condition not met within 15 s");
            }
            try {
                Thread.sleep(5);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AssertionError("interrupted while waiting", e);
            }
        }
    }
}
