package org.taskplan.client.informer;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.Map;
import java.util.Random;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.taskplan.client.api.ApiClient.ListOptions;
import org.taskplan.client.http.HttpApiClient;
import org.taskplan.client.model.Resource;
import org.taskplan.client.testsupport.FakeTaskplanServer;
import tools.jackson.databind.node.ObjectNode;

/**
 * Informer fault injection over HTTP: the fake server drops watch connections, delays batches, cuts them mid-line and
 * compacts its log under the informer. The cache must converge to the store, and a handler, which only sees the callbacks,
 * must end with the final state of every object (level-based, not edge-based).
 */
class InformerFaultInjectionTest {

    private static final String PLAN = "root";
    private static final String TYPE = "task";
    private static final SharedInformer.Settings FAST =
            new SharedInformer.Settings(Duration.ofMillis(50), null, Duration.ofMillis(5), Duration.ofMillis(50));

    private FakeTaskplanServer server;
    private HttpApiClient client;
    private SharedInformer<Resource> informer;

    @BeforeEach
    void setUp() throws Exception {
        server = new FakeTaskplanServer();
        client = HttpApiClient.builder(server.url()).build();
    }

    @AfterEach
    void tearDown() {
        if (informer != null) {
            informer.close();
        }
        client.close();
        server.close();
    }

    @Test
    void cacheAndHandlerConvergeUnderSeededWatchFaultsAndCompaction() {
        server.put(PLAN, TYPE, "t0", "initial");
        // The handler's own view of the world, built from the callbacks alone: id to the last version it was told
        // about.
        Map<String, Long> seenVersion = new ConcurrentHashMap<>();
        informer = new SharedInformer<>(client, ListOptions.of(PLAN, TYPE), resource -> resource, FAST);
        informer.addHandler(new SharedInformer.EventHandler<>() {
            @Override
            public void onAdd(Resource object) {
                seenVersion.put(object.id(), object.version());
            }

            @Override
            public void onUpdate(Resource oldObject, Resource newObject) {
                seenVersion.put(newObject.id(), newObject.version());
            }

            @Override
            public void onDelete(Resource lastObject) {
                seenVersion.remove(lastObject.id());
            }
        });
        informer.start();
        awaitTrue(informer::hasSynced);

        server.injectWatchFaults(2024);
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
            // Paced, so the watch streams many batches and the injected faults get draws to hit.
            pause();
        }

        Map<String, ObjectNode> expected = server.snapshot(PLAN, TYPE);
        awaitTrue(() -> sameAsStore(informer, expected));
        assertThat(informer.list()).hasSize(expected.size());
        awaitTrue(() -> handlerViewMatches(seenVersion, expected));
        assertThat(server.injectedFaults()).isPositive();
        assertThat(server.listRequests()).isGreaterThan(1);
        assertThat(server.watchRequests()).isGreaterThan(server.listRequests());
    }

    private static boolean sameAsStore(SharedInformer<Resource> informer, Map<String, ObjectNode> expected) {
        if (informer.list().size() != expected.size()) {
            return false;
        }
        for (Map.Entry<String, ObjectNode> entry : expected.entrySet()) {
            Resource cached = informer.get(PLAN, entry.getKey()).orElse(null);
            if (cached == null
                    || cached.version() != entry.getValue().path("version").longValue()) {
                return false;
            }
        }
        return true;
    }

    private static boolean handlerViewMatches(Map<String, Long> seenVersion, Map<String, ObjectNode> expected) {
        Map<String, Long> want = new TreeMap<>();
        expected.forEach((id, object) -> want.put(id, object.path("version").longValue()));
        return want.equals(new TreeMap<>(seenVersion));
    }

    private static void pause() {
        try {
            Thread.sleep(1);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError("interrupted while writing", e);
        }
    }

    private static void awaitTrue(BooleanSupplier condition) {
        long deadline = System.nanoTime() + Duration.ofSeconds(20).toNanos();
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline) {
                throw new AssertionError("condition not met within 20 s");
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
