package org.taskplan.server.watch;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.taskplan.server.core.ApiExceptions.GoneException;
import org.taskplan.server.core.Event;
import org.taskplan.server.core.Resource;
import org.taskplan.server.core.ResourceKey;
import org.taskplan.server.core.ResourceStore;
import org.taskplan.server.core.Selectors;
import org.taskplan.server.store.memory.InMemoryResourceStore;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

class WatchHubTest {

    private static final Instant T0 = Instant.parse("2026-12-19T09:00:00Z");
    private static final Clock CLOCK = Clock.fixed(T0, ZoneOffset.UTC);
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final List<WatchHub> hubs = new ArrayList<>();

    private ResourceStore store = new InMemoryResourceStore(CLOCK);

    private WatchHub hub(int ring) {
        WatchHub hub = new WatchHub(store, ring);
        hubs.add(hub);
        return hub;
    }

    @AfterEach
    void closeHubs() {
        hubs.forEach(WatchHub::close);
    }

    private static Resource res(String type, String plan, String id) {
        ObjectNode body = (ObjectNode) JSON.readTree("{}");
        return new Resource(type, plan, id, 0, T0, T0, "agent", "agent", Map.of(), null, body);
    }

    private void create(String type, String id) {
        store.create(res(type, "proj", id));
    }

    private static WatchItem.Change change(WatchItem item) {
        assertThat(item).isInstanceOf(WatchItem.Change.class);
        return (WatchItem.Change) item;
    }

    @Test
    void concurrentWatchersReceiveEveryEventOnceInRevisionOrder() throws Exception {
        WatchHub hub = hub(WatchHub.DEFAULT_RING_CAPACITY);
        int watchers = 8;
        int writers = 4;
        int perWriter = 50;
        int total = writers * perWriter;
        List<WatchSubscription> subs = new ArrayList<>();
        for (int w = 0; w < watchers; w++) {
            subs.add(hub.subscribe(0, WatchFilter.ofType("task"), 2 * total));
        }
        ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor();
        CountDownLatch start = new CountDownLatch(1);
        List<Future<List<Long>>> received = new ArrayList<>();
        for (WatchSubscription sub : subs) {
            received.add(pool.submit(() -> {
                start.await();
                List<Long> versions = new ArrayList<>();
                while (versions.size() < total) {
                    versions.add(change(sub.next(Duration.ofSeconds(5))).event().version());
                }
                return versions;
            }));
        }
        List<Future<?>> writes = new ArrayList<>();
        for (int t = 0; t < writers; t++) {
            int thread = t;
            writes.add(pool.submit(() -> {
                start.await();
                for (int i = 0; i < perWriter; i++) {
                    create("task", "t" + thread + "-" + i);
                }
                return null;
            }));
        }
        start.countDown();
        for (Future<?> f : writes) {
            f.get();
        }
        for (Future<List<Long>> f : received) {
            List<Long> versions = f.get();
            assertThat(versions).hasSize(total).isSorted();
            assertThat(new java.util.HashSet<>(versions)).hasSize(total);
        }
        pool.shutdown();
        subs.forEach(WatchSubscription::close);
    }

    @Test
    void resumeFromAMiddleRevisionDeliversTheRestAndThenLiveEvents() throws Exception {
        for (int i = 1; i <= 10; i++) {
            create("task", "t" + i);
        }
        WatchHub hub = hub(WatchHub.DEFAULT_RING_CAPACITY);
        WatchSubscription sub = hub.subscribe(5, WatchFilter.ofType("task"), 100);

        for (long expected = 6; expected <= 10; expected++) {
            assertThat(change(sub.next(Duration.ofSeconds(1))).event().version())
                    .isEqualTo(expected);
        }
        create("task", "t11");
        assertThat(change(sub.next(Duration.ofSeconds(1))).event().version()).isEqualTo(11);
        sub.close();
    }

    @Test
    void resumeOlderThanTheRingReplaysTheStoreLog() throws Exception {
        for (int i = 1; i <= 10; i++) {
            create("task", "t" + i);
        }
        WatchHub hub = hub(3); // buffer keeps only revisions 8..10
        WatchSubscription sub = hub.subscribe(5, WatchFilter.ofType("task"), 100);
        List<Long> versions = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            versions.add(change(sub.next(Duration.ofSeconds(1))).event().version());
        }
        assertThat(versions).containsExactly(6L, 7L, 8L, 9L, 10L);
        sub.close();
    }

    @Test
    void resumeFromACompactedRevisionIsGone() {
        for (int i = 1; i <= 10; i++) {
            create("task", "t" + i);
        }
        store.compact(6);
        WatchHub hub = hub(3);
        assertThatThrownBy(() -> hub.subscribe(2, WatchFilter.ofType("task"), 100))
                .isInstanceOf(GoneException.class);
    }

    @Test
    void lostEventsCloseTheWatchesThatNeededThem() throws Exception {
        WatchHub hub = hub(WatchHub.DEFAULT_RING_CAPACITY);
        WatchSubscription behind = hub.subscribe(0, WatchFilter.ofType("task"), 100);
        for (int i = 1; i <= 3; i++) {
            create("task", "t" + i);
        }
        WatchSubscription current = hub.subscribe(3, WatchFilter.ofType("task"), 100);
        store.compact(3);

        hub.onGone(3);

        WatchItem closed = behind.next(Duration.ofSeconds(1));
        assertThat(closed).isInstanceOf(WatchItem.Closed.class);
        assertThatThrownBy(() -> hub.requireResumable(((WatchItem.Closed) closed).resumeFrom()))
                .isInstanceOf(GoneException.class);
        assertThatThrownBy(() -> hub.subscribe(2, WatchFilter.ofType("task"), 100))
                .isInstanceOf(GoneException.class);
        assertThat(current.isClosed()).isFalse();
        create("task", "t4");
        assertThat(change(current.next(Duration.ofSeconds(1))).event().version())
                .isEqualTo(4);
        current.close();
    }

    @Test
    void overflowClosesOnlyTheSlowWatch() throws Exception {
        WatchHub hub = hub(WatchHub.DEFAULT_RING_CAPACITY);
        WatchSubscription slow = hub.subscribe(0, WatchFilter.ofType("task"), 2);
        WatchSubscription fast = hub.subscribe(0, WatchFilter.ofType("task"), 100);
        for (int i = 1; i <= 10; i++) {
            create("task", "t" + i);
        }
        for (long expected = 1; expected <= 10; expected++) {
            assertThat(change(fast.next(Duration.ofSeconds(1))).event().version())
                    .isEqualTo(expected);
        }
        WatchItem closed = slow.next(Duration.ofSeconds(1));
        assertThat(closed).isInstanceOf(WatchItem.Closed.class);
        assertThat(((WatchItem.Closed) closed).resumeFrom()).isEqualTo(0);
        assertThat(slow.isClosed()).isTrue();
        assertThat(fast.isClosed()).isFalse();
        assertThat(hub.subscriberCount()).isEqualTo(1);
        fast.close();
    }

    @Test
    void idleWatchGetsBookmarksCarryingTheCurrentRevision() throws Exception {
        create("task", "t1");
        create("task", "t2");
        create("task", "t3");
        WatchHub hub = hub(WatchHub.DEFAULT_RING_CAPACITY);
        WatchSubscription sub = hub.subscribe(3, WatchFilter.ofType("task"), 100);
        assertThat(sub.next(Duration.ofMillis(50))).isEqualTo(new WatchItem.Bookmark(3));

        create("task", "t4");
        assertThat(change(sub.next(Duration.ofSeconds(1))).event().version()).isEqualTo(4);

        store.create(res("note", "proj", "n1"));
        assertThat(sub.next(Duration.ofMillis(50))).isEqualTo(new WatchItem.Bookmark(5));
        sub.close();
        assertThat(sub.next(Duration.ofMillis(50))).isInstanceOf(WatchItem.Closed.class);
    }

    @Test
    void planScopeFollowsInheritedReads() throws Exception {
        WatchHub hub = hub(WatchHub.DEFAULT_RING_CAPACITY);
        WatchSubscription sub =
                hub.subscribe(0, new WatchFilter("task", java.util.Set.of("a.b"), false, null, null, null), 100);
        store.create(res("task", "a", "x"));
        store.create(res("task", "a.b", "y"));
        store.create(res("task", "a.b.c", "z"));
        store.create(res("task", "a.d", "w"));
        assertThat(change(sub.next(Duration.ofSeconds(1))).event().key().id()).isEqualTo("y");
        assertThat(sub.next(Duration.ofMillis(50))).isInstanceOf(WatchItem.Bookmark.class);
        sub.close();
    }

    private static Resource labelled(String id, Map<String, String> labels) {
        ObjectNode body = (ObjectNode) JSON.readTree("{}");
        return new Resource("item", "proj", id, 0, T0, T0, "agent", "agent", labels, null, body);
    }

    @Test
    void labelSelectorTransitionsAreDeliveredAsAddedModifiedAndSyntheticDeleted() throws Exception {
        WatchHub hub = hub(WatchHub.DEFAULT_RING_CAPACITY);
        WatchFilter ready = new WatchFilter(
                "item", java.util.Set.of(), false, Selectors.LabelSelector.parse("ready=true"), null, null);
        WatchSubscription sub = hub.subscribe(0, ready, 100);

        Resource a = store.create(labelled("a", Map.of("ready", "true")));
        Resource aStill = store.update(labelled("a", Map.of("ready", "true", "n", "1")), a.version());
        Resource aOut = store.update(labelled("a", Map.of("ready", "false")), aStill.version());
        Resource b = store.create(labelled("b", Map.of("ready", "false")));
        store.update(labelled("b", Map.of("ready", "false", "n", "2")), b.version()); // neither matches: nothing
        Resource aBack = store.update(labelled("a", Map.of("ready", "true")), aOut.version());

        WatchItem.Change added = change(sub.next(Duration.ofSeconds(1)));
        assertThat(added.event().type()).isEqualTo(Event.EventType.ADDED);
        assertThat(added.event().version()).isEqualTo(a.version());

        WatchItem.Change modified = change(sub.next(Duration.ofSeconds(1)));
        assertThat(modified.event().type()).isEqualTo(Event.EventType.MODIFIED);
        assertThat(modified.event().version()).isEqualTo(aStill.version());

        WatchItem.Change deleted = change(sub.next(Duration.ofSeconds(1)));
        assertThat(deleted.event().type()).isEqualTo(Event.EventType.DELETED);
        assertThat(deleted.event().version()).isEqualTo(aOut.version());
        assertThat(deleted.event().object().labels()).isEqualTo(Map.of("ready", "false"));

        WatchItem.Change reAdded = change(sub.next(Duration.ofSeconds(1)));
        assertThat(reAdded.event().type()).isEqualTo(Event.EventType.ADDED);
        assertThat(reAdded.event().version()).isEqualTo(aBack.version());

        assertThat(sub.next(Duration.ofMillis(50))).isEqualTo(new WatchItem.Bookmark(aBack.version()));
        sub.close();
    }

    private static Resource item(String id, String status, Map<String, String> labels) {
        ObjectNode body = JSON.createObjectNode().put("status", status);
        return new Resource("item", "proj", id, 0, T0, T0, "agent", "agent", labels, null, body);
    }

    private static WatchFilter filter(String labels, String fields) {
        return new WatchFilter(
                "item",
                java.util.Set.of(),
                false,
                Selectors.LabelSelector.parse(labels),
                Selectors.FieldSelector.parse(fields),
                null);
    }

    @Test
    void fieldSelectorTransitionsAreDeliveredAsAddedModifiedAndSyntheticDeleted() throws Exception {
        WatchSubscription sub = hub(WatchHub.DEFAULT_RING_CAPACITY).subscribe(0, filter(null, "status=started"), 100);

        store.create(item("a", "unstarted", Map.of())); // 1: nothing
        store.update(item("a", "started", Map.of()), null); // 2: enters
        store.update(item("a", "started", Map.of("n", "1")), null); // 3: stays
        store.update(item("a", "unstarted", Map.of()), null); // 4: leaves
        store.update(item("a", "closed", Map.of()), null); // 5: nothing

        assertThat(next(sub)).isEqualTo("ADDED 2");
        assertThat(next(sub)).isEqualTo("MODIFIED 3");
        assertThat(next(sub)).isEqualTo("DELETED 4");
        assertThat(sub.next(Duration.ofMillis(50))).isEqualTo(new WatchItem.Bookmark(5));
        sub.close();
    }

    @Test
    void labelAndFieldSelectorsTransitionTogether() throws Exception {
        WatchSubscription sub = hub(WatchHub.DEFAULT_RING_CAPACITY).subscribe(0, filter("k=v", "status=started"), 100);

        store.create(item("a", "started", Map.of())); // 1: nothing
        store.update(item("a", "unstarted", Map.of("k", "v")), null); // 2: each selector flips, never both at once
        store.update(item("a", "started", Map.of("k", "v")), null); // 3: enters by its field
        store.update(item("a", "unstarted", Map.of()), null); // 4: leaves by both
        store.update(item("a", "started", Map.of("k", "v")), null); // 5: enters by both

        assertThat(next(sub)).isEqualTo("ADDED 3");
        assertThat(next(sub)).isEqualTo("DELETED 4");
        assertThat(next(sub)).isEqualTo("ADDED 5");
        sub.close();
    }

    @Test
    void anEventWithoutItsPreviousFieldsIsJudgedOnTheNewState() {
        Resource now = item("a", "started", Map.of()).withVersion(2);
        Event recordedBefore = new Event(Event.EventType.MODIFIED, ResourceKey.of(now), 2, now, Map.of(), null);

        assertThat(filter(null, "status=started").deliver(recordedBefore)).isEqualTo(recordedBefore);
        assertThat(filter(null, "status=unstarted").deliver(recordedBefore)).isNull();
    }

    private static String next(WatchSubscription sub) throws Exception {
        Event event = change(sub.next(Duration.ofSeconds(1))).event();
        return event.type() + " " + event.version();
    }

    @Test
    void initialSubscriptionSeesTransitionsRecordedAfterItsRevision() throws Exception {
        WatchHub hub = hub(WatchHub.DEFAULT_RING_CAPACITY);
        Resource a = store.create(labelled("a", Map.of("ready", "true")));
        WatchFilter ready = new WatchFilter(
                "item", java.util.Set.of(), false, Selectors.LabelSelector.parse("ready=true"), null, null);
        WatchSubscription sub = hub.subscribe(a.version(), ready, 100);
        store.update(labelled("a", Map.of("ready", "false")), a.version());

        WatchItem.Change deleted = change(sub.next(Duration.ofSeconds(1)));
        assertThat(deleted.event().type()).isEqualTo(Event.EventType.DELETED);
        sub.close();
    }
}
