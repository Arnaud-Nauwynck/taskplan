package org.taskplan.server.store;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.taskplan.server.core.ApiExceptions.AlreadyExistsException;
import org.taskplan.server.core.ApiExceptions.NotFoundException;
import org.taskplan.server.core.ApiExceptions.VersionConflictException;
import org.taskplan.server.core.Event;
import org.taskplan.server.core.Event.EventType;
import org.taskplan.server.core.ListQuery;
import org.taskplan.server.core.Resource;
import org.taskplan.server.core.ResourceKey;
import org.taskplan.server.core.ResourceStore;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * Property-based concurrency suite every {@link ResourceStore} backend must pass (PRD-technical.md, Testing).
 *
 * <p>Each run draws a seed, then several threads issue a random mix of task creates, patches and deletes and lease
 * claims, renewals and releases against a small key pool, so that many writes conflict. Whatever interleaving the
 * threads produce, the run must satisfy:
 * <ul>
 *   <li>revisions are strictly increasing and gap-free: the events carry versions 1..n in delivery order and n equals
 *       the store's current revision;
 *   <li>every committed write appears exactly once in the event stream: the successful writes the threads observed
 *       equal the events, and each returned create or update matches the event at its version;
 *   <li>at most one live lease per task at any time: replaying the events, a lease is never added while live and is
 *       only changed or removed while live (no double claim, no release of a free lease);
 *   <li>a watcher that folded the events ends in the same state as the store's final list.
 * </ul>
 *
 * <p>The run count is {@code taskplan.concurrency.runs} (default 100); the operations per thread are
 * {@code taskplan.concurrency.ops} (default 40). A failing run reports its seed.
 */
public abstract class ResourceStoreConcurrencyContract {

    private static final int RUNS = Integer.getInteger("taskplan.concurrency.runs", 100);
    private static final int OPS_PER_THREAD = Integer.getInteger("taskplan.concurrency.ops", 40);
    private static final int THREADS = 4;
    private static final int TASK_KEYS = 5;
    private static final String PLAN = "proj";
    private static final String TASK = "task";
    private static final String LEASE = "lease";
    private static final Instant T0 = Instant.parse("2026-12-19T09:00:00Z");
    private static final JsonMapper JSON = JsonMapper.builder().build();

    /** A store that uses {@code clock} for expiry decisions. Each call must return an empty store. */
    protected abstract ResourceStore newStore(Clock clock);

    /** Releases resources held by a store returned from {@link #newStore}. */
    protected void release(ResourceStore store) {}

    @Test
    void randomConcurrentWorkloadsKeepTheInvariants() throws Exception {
        for (long seed = 1; seed <= RUNS; seed++) {
            runOnce(seed);
        }
    }

    private void runOnce(long seed) throws Exception {
        Clock clock = Clock.fixed(T0, ZoneOffset.UTC);
        ResourceStore store = newStore(clock);
        try {
            List<Event> events = Collections.synchronizedList(new ArrayList<>());
            ResourceStore.Subscription sub = store.watch(0, events::add);

            ConcurrentLinkedQueue<Resource> written = new ConcurrentLinkedQueue<>();
            AtomicInteger deletes = new AtomicInteger();
            runWorkload(store, seed, written, deletes);
            sub.close();

            checkInvariants(seed, store, events, written, deletes.get());
        } finally {
            release(store);
        }
    }

    private static void runWorkload(
            ResourceStore store, long seed, ConcurrentLinkedQueue<Resource> written, AtomicInteger deletes)
            throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(THREADS);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<?>> futures = new ArrayList<>();
        try {
            for (int t = 0; t < THREADS; t++) {
                Random rnd = new Random(seed * 1_000 + t);
                String holder = "w" + t;
                futures.add(pool.submit(() -> {
                    start.await();
                    for (int i = 0; i < OPS_PER_THREAD; i++) {
                        step(store, rnd, holder, written, deletes);
                    }
                    return null;
                }));
            }
            start.countDown();
            for (Future<?> f : futures) {
                f.get();
            }
        } finally {
            pool.shutdownNow();
        }
    }

    /** One random operation. Races that the store reports as conflicts are expected and counted as no write. */
    private static void step(
            ResourceStore store,
            Random rnd,
            String holder,
            ConcurrentLinkedQueue<Resource> written,
            AtomicInteger deletes) {
        String taskId = "t" + rnd.nextInt(TASK_KEYS);
        String leaseId = "lease-" + taskId;
        int op = rnd.nextInt(100);
        try {
            if (op < 20) {
                written.add(store.create(resource(TASK, taskId, body("title", holder + "-" + rnd.nextInt(1000)))));
            } else if (op < 40) {
                Optional<Resource> cur = store.get(new ResourceKey(TASK, PLAN, taskId));
                Long expected = rnd.nextBoolean() ? cur.map(Resource::version).orElse(null) : null;
                written.add(store.update(resource(TASK, taskId, body("patch", holder + rnd.nextInt(1000))), expected));
            } else if (op < 50) {
                Optional<Resource> cur = store.get(new ResourceKey(TASK, PLAN, taskId));
                if (cur.isPresent()) {
                    store.delete(ResourceKey.of(cur.get()), cur.get().version());
                    deletes.incrementAndGet();
                }
            } else if (op < 70) {
                // claim: creating a lease on a key that is already live must fail
                written.add(store.create(resource(LEASE, leaseId, body("holder", holder))));
            } else if (op < 85) {
                // renew: update the lease this worker read, with its version
                Optional<Resource> cur = store.get(new ResourceKey(LEASE, PLAN, leaseId));
                if (cur.isPresent()) {
                    written.add(store.update(
                            resource(LEASE, leaseId, body("holder", holder)),
                            cur.get().version()));
                }
            } else {
                // release: delete the lease this worker read, with its version
                Optional<Resource> cur = store.get(new ResourceKey(LEASE, PLAN, leaseId));
                if (cur.isPresent()) {
                    store.delete(ResourceKey.of(cur.get()), cur.get().version());
                    deletes.incrementAndGet();
                }
            }
        } catch (AlreadyExistsException | NotFoundException | VersionConflictException e) {
            // lost a race: no write was committed
        }
    }

    private static void checkInvariants(
            long seed, ResourceStore store, List<Event> events, ConcurrentLinkedQueue<Resource> written, int deletes) {
        List<Event> seen;
        synchronized (events) {
            seen = List.copyOf(events);
        }
        String ctx = "seed " + seed;

        // Revisions: strictly increasing, gap-free, equal to the store's revision.
        List<Long> versions = seen.stream().map(Event::version).toList();
        List<Long> expectedVersions = new ArrayList<>();
        for (long v = 1; v <= seen.size(); v++) {
            expectedVersions.add(v);
        }
        assertThat(versions).as(ctx + ": versions in delivery order").isEqualTo(expectedVersions);
        assertThat(store.currentRevision()).as(ctx + ": current revision").isEqualTo(seen.size());

        // Every committed write appears exactly once: the observed writes plus the observed deletes are the events.
        assertThat(written.size() + deletes)
                .as(ctx + ": observed writes = events")
                .isEqualTo(seen.size());
        Map<Long, Event> byVersion = new HashMap<>();
        for (Event e : seen) {
            assertThat(byVersion.put(e.version(), e))
                    .as(ctx + ": duplicate version")
                    .isNull();
        }
        for (Resource r : written) {
            Event e = byVersion.get(r.version());
            assertThat(e)
                    .as(ctx + ": event for write at version " + r.version())
                    .isNotNull();
            assertThat(e.type()).isIn(EventType.ADDED, EventType.MODIFIED);
            assertThat(e.key()).as(ctx + ": key of " + r.version()).isEqualTo(ResourceKey.of(r));
            assertThat(e.object()).as(ctx + ": object of " + r.version()).isEqualTo(r);
        }

        // At most one live lease per task: replay the lease events in order.
        Set<ResourceKey> liveLeases = new HashSet<>();
        for (Event e : seen) {
            if (!LEASE.equals(e.key().type())) {
                continue;
            }
            switch (e.type()) {
                case ADDED ->
                    assertThat(liveLeases.add(e.key()))
                            .as(ctx + ": double claim of " + e.key() + " at " + e.version())
                            .isTrue();
                case MODIFIED ->
                    assertThat(liveLeases.contains(e.key()))
                            .as(ctx + ": update of a free lease " + e.key() + " at " + e.version())
                            .isTrue();
                case DELETED ->
                    assertThat(liveLeases.remove(e.key()))
                            .as(ctx + ": release of a free lease " + e.key() + " at " + e.version())
                            .isTrue();
            }
        }

        // Watcher state: fold the events and compare with the final store state.
        Map<ResourceKey, Resource> watched = new HashMap<>();
        for (Event e : seen) {
            if (e.type() == EventType.DELETED) {
                watched.remove(e.key());
            } else {
                watched.put(e.key(), e.object());
            }
        }
        Map<ResourceKey, Resource> listed = new HashMap<>();
        for (String type : List.of(TASK, LEASE)) {
            store.list(ListQuery.all(type)).items().forEach(r -> listed.put(ResourceKey.of(r), r));
        }
        assertThat(watched).as(ctx + ": watcher state equals store state").isEqualTo(listed);
    }

    private static Resource resource(String type, String id, ObjectNode body) {
        return new Resource(type, PLAN, id, 0, T0, T0, "agent-1", "agent-1", null, null, body);
    }

    private static ObjectNode body(String field, String value) {
        ObjectNode node = JSON.createObjectNode();
        node.put(field, value);
        return node;
    }
}
