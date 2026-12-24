package org.taskplan.server.store;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.taskplan.server.core.ApiExceptions.AlreadyExistsException;
import org.taskplan.server.core.ApiExceptions.GoneException;
import org.taskplan.server.core.ApiExceptions.InvalidException;
import org.taskplan.server.core.ApiExceptions.NotFoundException;
import org.taskplan.server.core.ApiExceptions.VersionConflictException;
import org.taskplan.server.core.AuditPage;
import org.taskplan.server.core.AuditQuery;
import org.taskplan.server.core.AuditRecord;
import org.taskplan.server.core.Event;
import org.taskplan.server.core.Event.EventType;
import org.taskplan.server.core.ListQuery;
import org.taskplan.server.core.ListResult;
import org.taskplan.server.core.Mutation;
import org.taskplan.server.core.Resource;
import org.taskplan.server.core.ResourceKey;
import org.taskplan.server.core.ResourceStore;
import org.taskplan.server.core.Selectors;
import org.taskplan.server.core.TypeDefinition;
import org.taskplan.server.core.WriteContext;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * Contract suite every {@link ResourceStore} backend must pass. A backend's test class extends this class and
 * implements {@link #newStore(Clock)}; the clock is the one the store must use for expiry.
 */
public abstract class ResourceStoreContract {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final Instant T0 = Instant.parse("2026-12-19T09:00:00Z");

    /** A store that uses {@code clock} for expiry decisions. */
    protected abstract ResourceStore newStore(Clock clock);

    /** Clock whose time the test moves forward explicitly. */
    protected static final class TestClock extends Clock {
        private Instant now = T0;

        void advance(Duration d) {
            now = now.plus(d);
        }

        @Override
        public java.time.ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(java.time.ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }

    protected static Resource res(String type, String plan, String id, String bodyJson) {
        return res(type, plan, id, bodyJson, null, null);
    }

    protected static Resource res(
            String type, String plan, String id, String bodyJson, Map<String, String> labels, Instant expire) {
        ObjectNode body = (ObjectNode) JSON.readTree(bodyJson);
        return new Resource(type, plan, id, 0, T0, T0, "agent-1", "agent-1", labels, expire, body);
    }

    private static ResourceKey key(String type, String plan, String id) {
        return new ResourceKey(type, plan, id);
    }

    /** Subscribes from {@code fromRevision} and returns the events collected so far (thread-safe list). */
    private static List<Event> collect(ResourceStore store, long fromRevision, List<ResourceStore.Subscription> subs) {
        List<Event> events = Collections.synchronizedList(new ArrayList<>());
        subs.add(store.watch(fromRevision, events::add));
        return events;
    }

    @Test
    void createThenGetReturnsTheStoredResourceWithAssignedVersion() {
        ResourceStore store = newStore(new TestClock());

        Resource created = store.create(res("task", "proj", "2026-12-19:1", "{\"title\":\"a\"}"));

        assertThat(created.version()).isEqualTo(1);
        assertThat(store.get(key("task", "proj", "2026-12-19:1"))).contains(created);
        assertThat(store.currentRevision()).isEqualTo(1);
    }

    @Test
    void getOfAnAbsentKeyIsEmpty() {
        assertThat(newStore(new TestClock()).get(key("task", "proj", "nope"))).isEmpty();
    }

    @Test
    void createOnALiveKeyFailsWithAlreadyExists() {
        ResourceStore store = newStore(new TestClock());
        store.create(res("task", "proj", "t1", "{}"));

        assertThatThrownBy(() -> store.create(res("task", "proj", "t1", "{}")))
                .isInstanceOf(AlreadyExistsException.class);
        assertThat(store.currentRevision()).isEqualTo(1);
    }

    @Test
    void updateWithMatchingVersionSucceedsAndStaleVersionConflicts() {
        ResourceStore store = newStore(new TestClock());
        Resource v1 = store.create(res("task", "proj", "t1", "{\"title\":\"a\"}"));

        Resource v2 = store.update(res("task", "proj", "t1", "{\"title\":\"b\"}"), v1.version());

        assertThat(v2.version()).isEqualTo(2);
        assertThat(store.get(key("task", "proj", "t1"))
                        .orElseThrow()
                        .body()
                        .get("title")
                        .stringValue())
                .isEqualTo("b");
        assertThatThrownBy(() -> store.update(res("task", "proj", "t1", "{}"), v1.version()))
                .isInstanceOf(VersionConflictException.class)
                .hasMessageContaining("stale");
    }

    @Test
    void updateWithNullExpectedVersionSkipsTheCheck() {
        ResourceStore store = newStore(new TestClock());
        store.create(res("task", "proj", "t1", "{}"));
        store.create(res("task", "proj", "t2", "{}"));

        Resource updated = store.update(res("task", "proj", "t1", "{\"x\":1}"), null);

        assertThat(updated.version()).isEqualTo(3);
    }

    @Test
    void updateAndDeleteOfAnAbsentKeyAreNotFound() {
        ResourceStore store = newStore(new TestClock());

        assertThatThrownBy(() -> store.update(res("task", "proj", "x", "{}"), null))
                .isInstanceOf(NotFoundException.class);
        assertThatThrownBy(() -> store.delete(key("task", "proj", "x"), null)).isInstanceOf(NotFoundException.class);
    }

    @Test
    void deleteRemovesTheResourceAndEmitsDeletedWithLastState() {
        ResourceStore store = newStore(new TestClock());
        Resource v1 = store.create(res("task", "proj", "t1", "{\"title\":\"a\"}"));
        List<ResourceStore.Subscription> subs = new ArrayList<>();
        List<Event> events = collect(store, 0, subs);

        store.delete(key("task", "proj", "t1"), v1.version());

        assertThat(store.get(key("task", "proj", "t1"))).isEmpty();
        assertThat(events).hasSize(2);
        Event deleted = events.get(1);
        assertThat(deleted.type()).isEqualTo(EventType.DELETED);
        assertThat(deleted.version()).isEqualTo(2);
        assertThat(deleted.object().body().get("title").stringValue()).isEqualTo("a");
        subs.forEach(ResourceStore.Subscription::close);
    }

    @Test
    void deleteWithStaleVersionConflicts() {
        ResourceStore store = newStore(new TestClock());
        store.create(res("task", "proj", "t1", "{}"));

        assertThatThrownBy(() -> store.delete(key("task", "proj", "t1"), 99L))
                .isInstanceOf(VersionConflictException.class);
        assertThat(store.get(key("task", "proj", "t1"))).isPresent();
    }

    @Test
    void revisionIsMonotonicAndEqualsTheLastVersion() {
        ResourceStore store = newStore(new TestClock());
        long last = 0;
        for (int i = 1; i <= 5; i++) {
            Resource r = store.create(res("task", "proj", "t" + i, "{}"));
            assertThat(r.version()).isGreaterThan(last);
            last = r.version();
        }
        assertThat(store.currentRevision()).isEqualTo(last);
    }

    @Test
    void eachWriteEmitsExactlyOneEventInOrder() {
        ResourceStore store = newStore(new TestClock());
        List<ResourceStore.Subscription> subs = new ArrayList<>();
        List<Event> events = collect(store, 0, subs);

        Resource a = store.create(res("task", "proj", "a", "{}"));
        store.update(res("task", "proj", "a", "{\"n\":1}"), a.version());
        store.delete(key("task", "proj", "a"), null);

        assertThat(events)
                .extracting(Event::type)
                .containsExactly(EventType.ADDED, EventType.MODIFIED, EventType.DELETED);
        assertThat(events).extracting(Event::version).containsExactly(1L, 2L, 3L);
        assertThat(events.get(1).object().version()).isEqualTo(2L);
        subs.forEach(ResourceStore.Subscription::close);
    }

    @Test
    void aModifiedEventCarriesTheStateBeforeTheChange() {
        ResourceStore store = newStore(new TestClock());
        Resource before = store.create(res(
                "task",
                "proj",
                "a",
                "{\"status\":\"started\",\"same\":1,\"gone\":{\"x\":[1,2]}}",
                Map.of("k", "v"),
                T0.plusSeconds(60)));
        store.update(res("task", "proj", "a", "{\"status\":\"unstarted\",\"same\":1,\"new\":true}"), before.version());
        List<ResourceStore.Subscription> subs = new ArrayList<>();
        List<Event> events = collect(store, 0, subs);

        assertThat(events.getFirst().previousFields()).isNull();
        Event modified = events.getLast();
        assertThat(modified.previous()).isEqualTo(before);
        assertThat(modified.previousFields().propertyNames())
                .containsExactlyInAnyOrder("version", "expireTime", "status", "gone", "new");
        subs.forEach(ResourceStore.Subscription::close);
    }

    @Test
    void watchResumesAfterARevisionAndThenDeliversLiveEvents() {
        ResourceStore store = newStore(new TestClock());
        store.create(res("task", "proj", "a", "{}"));
        store.create(res("task", "proj", "b", "{}"));
        List<ResourceStore.Subscription> subs = new ArrayList<>();
        List<Event> events = collect(store, 1, subs);

        assertThat(events).extracting(Event::version).containsExactly(2L);
        store.create(res("task", "proj", "c", "{}"));
        assertThat(events).extracting(Event::version).containsExactly(2L, 3L);
        subs.forEach(ResourceStore.Subscription::close);
    }

    @Test
    void closedWatchReceivesNothingMore() {
        ResourceStore store = newStore(new TestClock());
        List<ResourceStore.Subscription> subs = new ArrayList<>();
        List<Event> events = collect(store, 0, subs);
        subs.getFirst().close();

        store.create(res("task", "proj", "a", "{}"));

        assertThat(events).isEmpty();
    }

    @Test
    void watchFromACompactedRevisionIsGone() {
        ResourceStore store = newStore(new TestClock());
        store.create(res("task", "proj", "a", "{}"));
        store.create(res("task", "proj", "b", "{}"));
        store.create(res("task", "proj", "c", "{}"));

        store.compact(2);

        assertThatThrownBy(() -> store.watch(1, e -> {})).isInstanceOf(GoneException.class);
        List<ResourceStore.Subscription> subs = new ArrayList<>();
        List<Event> events = collect(store, 2, subs);
        assertThat(events).extracting(Event::version).containsExactly(3L);
        subs.forEach(ResourceStore.Subscription::close);
    }

    @Test
    void expiredResourceIsAbsentAndCreateReplacesIt() {
        TestClock clock = new TestClock();
        ResourceStore store = newStore(clock);
        Instant expire = T0.plusSeconds(60);
        store.create(res("lease", "proj", "t1", "{\"holder\":\"a\"}", null, expire));
        List<ResourceStore.Subscription> subs = new ArrayList<>();
        List<Event> events = collect(store, 0, subs);

        clock.advance(Duration.ofSeconds(61));

        assertThat(store.get(key("lease", "proj", "t1"))).isEmpty();
        assertThat(store.list(ListQuery.all("lease")).items()).isEmpty();
        assertThatThrownBy(() -> store.update(res("lease", "proj", "t1", "{}"), null))
                .isInstanceOf(NotFoundException.class);

        Resource replaced = store.create(res("lease", "proj", "t1", "{\"holder\":\"b\"}"));

        assertThat(replaced.body().get("holder").stringValue()).isEqualTo("b");
        assertThat(events.getLast().type()).isEqualTo(EventType.ADDED);
        subs.forEach(ResourceStore.Subscription::close);
    }

    @Test
    void expiredUnderFindsOnlyTheExpiredKey() {
        TestClock clock = new TestClock();
        ResourceStore store = newStore(clock);
        store.create(res("lease", "proj", "t1", "{\"holder\":\"a\"}", null, T0.plusSeconds(60)));
        store.create(res("lease", "proj", "t2", "{\"holder\":\"b\"}", null, T0.plusSeconds(3600)));

        assertThat(store.expiredUnder(key("lease", "proj", "t1"))).isEmpty();
        clock.advance(Duration.ofSeconds(61));

        assertThat(store.expiredUnder(key("lease", "proj", "t1"))).isPresent();
        assertThat(store.expiredUnder(key("lease", "proj", "t2"))).isEmpty();
        assertThat(store.expiredUnder(key("lease", "proj", "absent"))).isEmpty();
    }

    @Test
    void listFiltersByTypePlanLabelAndField() {
        ResourceStore store = newStore(new TestClock());
        store.create(res("task", "proj", "a", "{\"status\":\"open\"}", Map.of("area", "api"), null));
        store.create(res("task", "proj", "b", "{\"status\":\"done\"}", Map.of("area", "api"), null));
        store.create(res("task", "proj", "c", "{\"status\":\"open\"}", Map.of("area", "ui"), null));
        store.create(res("task", "proj.sub", "d", "{\"status\":\"open\"}", Map.of("area", "api"), null));
        store.create(res("comment", "proj", "e", "{}", null, null));

        List<String> exact = ids(store.list(new ListQuery("task", Set.of("proj"), false, null, null, 0, null)));
        assertThat(exact).containsExactly("a", "b", "c");

        List<String> inherited = ids(store.list(new ListQuery("task", Set.of("proj"), true, null, null, 0, null)));
        assertThat(inherited).containsExactly("a", "b", "c", "d");

        List<String> byLabel =
                ids(store.list(new ListQuery("task", Set.of("proj"), true, Map.of("area", "api"), null, 0, null)));
        assertThat(byLabel).containsExactly("a", "b", "d");

        List<String> byField =
                ids(store.list(new ListQuery("task", null, false, null, Map.of("status", "open"), 0, null)));
        assertThat(byField).containsExactly("a", "c", "d");
    }

    @Test
    void fieldSelectorsCompareByTheTypeOfTheField() {
        ResourceStore store = newStore(new TestClock());
        store.create(res(
                "task",
                "proj",
                "a",
                "{\"status\":\"started\",\"priority\":2,\"note\":\"x,y (z) \\\"q\\\"\",\"tags\":[\"u\",\"v\"],"
                        + "\"due\":\"2026-12-19T10:00:00+02:00\"}"));
        store.create(res(
                "task",
                "proj",
                "b",
                "{\"status\":\"completed\",\"priority\":10,\"note\":\"x\",\"tags\":[\"w\"],"
                        + "\"due\":\"2026-12-19T09:00:00Z\"}"));
        store.create(res("task", "proj", "c", "{\"status\":\"backlog\"}"));
        TypeDefinition definition = new TypeDefinition(
                "task",
                TypeDefinition.IdStrategy.NAME,
                null,
                TypeDefinition.Scope.PLAN,
                (ObjectNode) JSON.readTree("{\"type\":\"object\",\"properties\":{\"priority\":{\"type\":\"integer\"},"
                        + "\"due\":{\"type\":\"string\",\"format\":\"date-time\"}}}"),
                List.of("status", "priority", "note", "tags[]", "due"),
                List.of(),
                List.of(),
                List.of(),
                false);

        Map<String, List<String>> expected = new LinkedHashMap<>();
        expected.put("status in (completed,started)", List.of("a", "b"));
        expected.put("note=\"x,y (z) \\\"q\\\"\"", List.of("a"));
        expected.put("note in (\"x,y (z) \\\"q\\\"\",x)", List.of("a", "b"));
        expected.put("priority<=2", List.of("a"));
        expected.put("priority>9", List.of("b"));
        expected.put("priority=2.0", List.of("a"));
        expected.put("priority!=1e1", List.of("a", "c"));
        expected.put("priority in (2.00,10)", List.of("a", "b"));
        expected.put("tags[] in (v,w)", List.of("a", "b"));
        expected.put("tags!=u", List.of("b", "c"));
        // 10:00+02:00 is 08:00Z, before 09:00Z, although its text is greater
        expected.put("due<2026-12-19T09:00:00Z", List.of("a"));
        expected.put("due=2026-12-19T08:00:00Z", List.of("a"));
        expected.put("due!=2026-12-19T08:00:00Z", List.of("b", "c"));
        expected.put("due in (2026-12-19T08:00:00Z,\"2026-12-19T11:00:00+02:00\")", List.of("a", "b"));
        expected.put("createdTime in (2026-12-19T09:00:00Z),id in (a,c)", List.of("a", "c"));
        expected.forEach((text, matches) -> {
            Selectors.FieldSelector fields = Selectors.FieldSelector.parse(text).typedBy(definition);
            ListQuery query = new ListQuery("task", null, false, null, fields, List.of(), 0, null);
            assertThat(ids(store.list(query))).as(text).containsExactlyElementsOf(matches);
        });
    }

    @Test
    void theSubtreeOfTheRootPlanIsEveryPlan() {
        ResourceStore store = newStore(new TestClock());
        store.create(res("task", "root", "a", "{}", null, null));
        store.create(res("task", "proj", "b", "{}", null, null));
        store.create(res("task", "other.sub", "c", "{}", null, null));

        assertThat(ids(store.list(new ListQuery("task", Set.of("root"), true, null, null, 0, null))))
                .containsExactlyInAnyOrder("a", "b", "c");
        assertThat(ids(store.list(new ListQuery("task", Set.of("root"), false, null, null, 0, null))))
                .containsExactly("a");
    }

    @Test
    void withIdFindsTheResourceInEveryPlanAndIgnoresOtherTypesAndExpired() {
        TestClock clock = new TestClock();
        ResourceStore store = newStore(clock);
        store.create(res("task", "proj", "a", "{}", null, null));
        store.create(res("task", "proj.sub", "a", "{}", null, null));
        store.create(res("task", "proj.sub", "b", "{}", null, null));
        store.create(res("comment", "proj", "a", "{}", null, null));
        store.create(res("task", "other", "x", "{}", null, clock.instant().plusSeconds(5)));

        assertThat(store.withId("task", "a")).extracting(r -> r.plan()).containsExactlyInAnyOrder("proj", "proj.sub");
        assertThat(store.withId("task", "b")).extracting(r -> r.plan()).containsExactly("proj.sub");
        assertThat(store.withId("task", "missing")).isEmpty();

        clock.advance(Duration.ofSeconds(10));
        assertThat(store.withId("task", "x")).isEmpty();
    }

    @Test
    void listPagesCoverEveryItemOnce() {
        ResourceStore store = newStore(new TestClock());
        for (String id : List.of("a", "b", "c", "d", "e")) {
            store.create(res("task", "proj", id, "{}"));
        }

        List<String> seen = new ArrayList<>();
        String token = null;
        int pages = 0;
        do {
            var page = store.list(new ListQuery("task", null, false, null, null, 2, token));
            seen.addAll(ids(page));
            token = page.continueToken();
            pages++;
            assertThat(page.revision()).isEqualTo(5);
        } while (token != null);

        assertThat(seen).containsExactly("a", "b", "c", "d", "e");
        assertThat(pages).isEqualTo(3);
    }

    @Test
    void listSortsByKeysWithDescendingAndKeyTieBreak() {
        ResourceStore store = newStore(new TestClock());
        store.create(res("task", "proj", "a", "{\"priority\":1}"));
        store.create(res("task", "proj", "b", "{\"priority\":3}"));
        store.create(res("task", "proj", "c", "{\"priority\":3}"));
        store.create(res("task", "proj", "d", "{}"));

        List<String> byPriorityDesc = ids(store.list(new ListQuery(
                "task", null, false, null, null, List.of(new Selectors.SortKey("priority", true)), 0, null)));
        assertThat(byPriorityDesc).containsExactly("d", "b", "c", "a");

        List<String> byId = ids(store.list(
                new ListQuery("task", null, false, null, null, List.of(new Selectors.SortKey("id", true)), 0, null)));
        assertThat(byId).containsExactly("d", "c", "b", "a");
    }

    @Test
    void missingSortValuesComeLastAscendingAndFirstDescendingAcrossPages() {
        ResourceStore store = newStore(new TestClock());
        store.create(res("task", "proj", "a", "{}"));
        store.create(res("task", "proj", "b", "{\"priority\":1}"));
        store.create(res("task", "proj", "c", "{\"priority\":null}"));
        store.create(res("task", "proj", "d", "{\"priority\":0}"));
        store.create(res("task", "proj", "e", "{}"));

        // short pages put continue tokens after items with and without a value
        for (int limit : new int[] {0, 1, 2}) {
            assertThat(sortedIds(store, new Selectors.SortKey("priority", false), limit))
                    .containsExactly("d", "b", "a", "c", "e");
            // equal values, the missing ones included, stay in key order in both directions
            assertThat(sortedIds(store, new Selectors.SortKey("priority", true), limit))
                    .containsExactly("a", "c", "e", "b", "d");
        }
    }

    @Test
    void resourcesWithoutExpireTimeSortLastAscendingAndFirstDescending() {
        ResourceStore store = newStore(new TestClock());
        store.create(res("task", "proj", "a", "{}"));
        store.create(res("task", "proj", "b", "{}", null, T0.plusSeconds(7200)));
        store.create(res("task", "proj", "c", "{}", null, T0.plusSeconds(3600)));

        for (int limit : new int[] {0, 1}) {
            assertThat(sortedIds(store, new Selectors.SortKey("expireTime", false), limit))
                    .containsExactly("c", "b", "a");
            assertThat(sortedIds(store, new Selectors.SortKey("expireTime", true), limit))
                    .containsExactly("a", "b", "c");
        }
    }

    @Test
    void expireTimesBeyondNanosecondRangeSortByInstantAcrossPages() {
        ResourceStore store = newStore(new TestClock());
        store.create(res("task", "proj", "a", "{}", null, Instant.parse("9999-01-01T00:00:00Z")));
        store.create(res("task", "proj", "b", "{}", null, T0.plusSeconds(3600)));
        store.create(res("task", "proj", "c", "{}", null, Instant.parse("2263-01-01T00:00:00.000001Z")));

        for (int limit : new int[] {0, 1}) {
            assertThat(sortedIds(store, new Selectors.SortKey("expireTime", false), limit))
                    .containsExactly("b", "c", "a");
            assertThat(sortedIds(store, new Selectors.SortKey("expireTime", true), limit))
                    .containsExactly("a", "c", "b");
        }
    }

    private static List<String> sortedIds(ResourceStore store, Selectors.SortKey key, int limit) {
        List<String> seen = new ArrayList<>();
        String token = null;
        do {
            var page = store.list(new ListQuery("task", null, false, null, null, List.of(key), limit, token));
            seen.addAll(ids(page));
            token = page.continueToken();
        } while (token != null);
        return seen;
    }

    @Test
    void sortedPagesCoverEveryItemOnceAndRefuseAForeignToken() {
        ResourceStore store = newStore(new TestClock());
        for (int i = 0; i < 25; i++) {
            store.create(res("task", "proj", "t" + i, "{\"rank\":" + (i % 4) + "}"));
        }
        List<Selectors.SortKey> sort = List.of(new Selectors.SortKey("rank", false));
        List<String> seen = new ArrayList<>();
        String token = null;
        do {
            var page = store.list(new ListQuery("task", null, false, null, null, sort, 4, token));
            seen.addAll(ids(page));
            token = page.continueToken();
        } while (token != null);

        assertThat(seen).hasSize(25).doesNotHaveDuplicates();
        List<Integer> ranks = seen.stream()
                .map(id -> store.get(new ResourceKey("task", "proj", id)).orElseThrow())
                .map(r -> r.body().get("rank").intValue())
                .toList();
        assertThat(ranks).isSorted();

        var first = store.list(new ListQuery("task", null, false, null, null, sort, 4, null));
        assertThatThrownBy(() ->
                        store.list(new ListQuery("task", null, false, null, null, List.of(), 4, first.continueToken())))
                .isInstanceOf(InvalidException.class);
    }

    @Test
    void batchIsAllOrNothing() {
        ResourceStore store = newStore(new TestClock());
        store.create(res("task", "proj", "a", "{}"));
        List<ResourceStore.Subscription> subs = new ArrayList<>();
        List<Event> events = collect(store, 1, subs);

        assertThatThrownBy(() -> store.commit(List.of(
                        new Mutation.Create(res("task", "proj", "b", "{}")),
                        new Mutation.Update(res("task", "proj", "missing", "{}"), null))))
                .isInstanceOf(NotFoundException.class);

        assertThat(store.get(key("task", "proj", "b"))).isEmpty();
        assertThat(store.currentRevision()).isEqualTo(1);
        assertThat(events).isEmpty();
        subs.forEach(ResourceStore.Subscription::close);
    }

    @Test
    void batchAppliesInOrderAndSeesItsOwnPendingWrites() {
        ResourceStore store = newStore(new TestClock());
        List<ResourceStore.Subscription> subs = new ArrayList<>();
        List<Event> events = collect(store, 0, subs);

        List<Resource> results = store.commit(List.of(
                new Mutation.Create(res("task", "proj", "a", "{\"n\":1}")),
                new Mutation.Update(res("task", "proj", "a", "{\"n\":2}"), 1L)));

        assertThat(results).extracting(Resource::version).containsExactly(1L, 2L);
        assertThat(events).extracting(Event::type).containsExactly(EventType.ADDED, EventType.MODIFIED);
        assertThat(store.get(key("task", "proj", "a")).orElseThrow().version()).isEqualTo(2L);
        subs.forEach(ResourceStore.Subscription::close);
    }

    @Test
    void dayIdsCountPerDayString() {
        ResourceStore store = newStore(new TestClock());
        LocalDate d1 = LocalDate.parse("2026-12-19");
        LocalDate d2 = LocalDate.parse("2026-12-20");

        assertThat(store.nextDayId(d1)).isEqualTo("2026-12-19:1");
        assertThat(store.nextDayId(d1)).isEqualTo("2026-12-19:2");
        assertThat(store.nextDayId(d2)).isEqualTo("2026-12-20:1");
    }

    @Test
    void concurrentCreatesGetUniqueRevisionsAndNoLostEvents() throws Exception {
        ResourceStore store = newStore(new TestClock());
        List<ResourceStore.Subscription> subs = new ArrayList<>();
        List<Event> events = collect(store, 0, subs);
        int threads = 8;
        int perThread = 50;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<?>> futures = new ArrayList<>();
        for (int t = 0; t < threads; t++) {
            int thread = t;
            futures.add(pool.submit(() -> {
                start.await();
                for (int i = 0; i < perThread; i++) {
                    store.create(res("task", "proj", "t" + thread + "-" + i, "{}"));
                }
                return null;
            }));
        }
        start.countDown();
        for (Future<?> f : futures) {
            f.get();
        }
        pool.shutdown();

        int total = threads * perThread;
        assertThat(store.currentRevision()).isEqualTo(total);
        assertThat(store.list(ListQuery.all("task")).items()).hasSize(total);
        assertThat(events).hasSize(total);
        assertThat(events).extracting(Event::version).doesNotHaveDuplicates();
        subs.forEach(ResourceStore.Subscription::close);
    }

    @Test
    void concurrentUpdatesWithTheSameExpectedVersionLetExactlyOneWin() throws Exception {
        ResourceStore store = newStore(new TestClock());
        Resource base = store.create(res("task", "proj", "t1", "{\"n\":0}"));
        int writers = 8;
        ExecutorService pool = Executors.newFixedThreadPool(writers);
        CountDownLatch start = new CountDownLatch(1);
        AtomicInteger wins = new AtomicInteger();
        AtomicInteger conflicts = new AtomicInteger();
        List<Future<?>> futures = new ArrayList<>();
        for (int w = 0; w < writers; w++) {
            int writer = w;
            futures.add(pool.submit(() -> {
                start.await();
                try {
                    store.update(res("task", "proj", "t1", "{\"n\":" + writer + "}"), base.version());
                    wins.incrementAndGet();
                } catch (VersionConflictException e) {
                    conflicts.incrementAndGet();
                }
                return null;
            }));
        }
        start.countDown();
        for (Future<?> f : futures) {
            f.get();
        }
        pool.shutdown();

        assertThat(wins.get()).isEqualTo(1);
        assertThat(conflicts.get()).isEqualTo(writers - 1);
        assertThat(store.currentRevision()).isEqualTo(2);
    }

    @Test
    void everyWriteAppendsOneAuditRecordWithItsVerbAndDiff() {
        ResourceStore store = newStore(new TestClock());
        Resource v1 = store.create(res("task", "proj", "t1", "{\"title\":\"a\",\"done\":false}"));
        Resource v2 = store.update(res("task", "proj", "t1", "{\"title\":\"b\",\"done\":false}"), v1.version());
        store.delete(key("task", "proj", "t1"), v2.version());

        List<AuditRecord> records = store.audit(query(null)).items();
        assertThat(records).hasSize(3);
        assertThat(records).extracting(AuditRecord::verb).containsExactly("create", "replace", "delete");
        assertThat(records).extracting(AuditRecord::revision).containsExactly(1L, 2L, 3L);
        assertThat(records).allSatisfy(r -> assertThat(r.actor()).isEqualTo("agent-1"));
        assertThat(records.get(0).patch().get(0).get("op").stringValue()).isEqualTo("add");
        assertThat(records.get(0).patch().get(0).get("value").get("title").stringValue())
                .isEqualTo("a");
        // The diff covers the whole document, so the version changes too; the body change is one of its operations.
        JsonNode diff = records.get(1).patch();
        assertThat(diff)
                .extracting(n -> n.get("path").stringValue())
                .contains("/title")
                .doesNotContain("/done");
        JsonNode title = null;
        for (JsonNode op : diff) {
            if ("/title".equals(op.get("path").stringValue())) {
                title = op;
            }
        }
        assertThat(title).isNotNull();
        assertThat(title.get("op").stringValue()).isEqualTo("replace");
        assertThat(title.get("value").stringValue()).isEqualTo("b");
        assertThat(records.get(2).patch().get(0).get("op").stringValue()).isEqualTo("remove");
    }

    @Test
    void auditRecordsTheWriteContextOfTheRequest() {
        ResourceStore store = newStore(new TestClock());
        Resource v1 = store.create(res("task", "proj", "t1", "{\"title\":\"a\"}"));
        WriteContext ctx = new WriteContext("alice", "patch", "req-42");
        ScopedValue.where(WriteContext.CURRENT, ctx)
                .run(() -> store.update(res("task", "proj", "t1", "{\"title\":\"b\"}"), v1.version()));

        AuditRecord last = store.audit(query(null)).items().getLast();
        assertThat(last.actor()).isEqualTo("alice");
        assertThat(last.verb()).isEqualTo("patch");
        assertThat(last.requestId()).isEqualTo("req-42");
    }

    @Test
    void expiredResourceReplacedByCreateIsAuditedAsDeleteThenCreate() {
        TestClock clock = new TestClock();
        ResourceStore store = newStore(clock);
        store.create(res("lease", "proj", "l1", "{}", null, T0.plusSeconds(10)));
        clock.advance(Duration.ofSeconds(20));
        store.create(res("lease", "proj", "l1", "{}"));

        List<AuditRecord> records = store.audit(query(null)).items();
        assertThat(records).extracting(AuditRecord::verb).containsExactly("create", "delete", "create");
        assertThat(records).extracting(AuditRecord::revision).containsExactly(1L, 2L, 3L);
    }

    @Test
    void auditSurvivesCompactionOfTheEventStream() {
        ResourceStore store = newStore(new TestClock());
        store.create(res("task", "proj", "t1", "{}"));
        store.create(res("task", "proj", "t2", "{}"));
        store.compact(store.currentRevision());

        assertThat(store.audit(query(null)).items()).hasSize(2);
    }

    @Test
    void auditQueryFiltersByTypePlanIdActorAndSince() {
        TestClock clock = new TestClock();
        ResourceStore store = newStore(clock);
        store.create(res("task", "proj", "t1", "{}"));
        clock.advance(Duration.ofMinutes(5));
        store.create(res("comment", "proj.sub", "c1", "{}"));
        store.create(res("task", "other", "t2", "{}"));

        assertThat(store.audit(new AuditQuery("task", null, null, null, null, 10, null))
                        .items())
                .extracting(AuditRecord::id)
                .containsExactly("t1", "t2");
        assertThat(store.audit(new AuditQuery(null, "proj.sub", null, null, null, 10, null))
                        .items())
                .extracting(AuditRecord::id)
                .containsExactly("c1");
        assertThat(store.audit(new AuditQuery(null, null, "t2", null, null, 10, null))
                        .items())
                .extracting(AuditRecord::plan)
                .containsExactly("other");
        assertThat(store.audit(new AuditQuery(null, null, null, "nobody", null, 10, null))
                        .items())
                .isEmpty();
        assertThat(store.audit(new AuditQuery(null, null, null, null, T0.plusSeconds(60), 10, null))
                        .items())
                .extracting(AuditRecord::id)
                .containsExactly("c1", "t2");
    }

    @Test
    void auditPagesCoverEveryRecordOnceInRevisionOrder() {
        ResourceStore store = newStore(new TestClock());
        for (int i = 0; i < 5; i++) {
            store.create(res("task", "proj", "t" + i, "{}"));
        }

        List<Long> seen = new ArrayList<>();
        String token = null;
        do {
            AuditPage page = store.audit(new AuditQuery(null, null, null, null, null, 2, token));
            page.items().forEach(r -> seen.add(r.revision()));
            token = page.continueToken();
        } while (token != null);

        assertThat(seen).containsExactly(1L, 2L, 3L, 4L, 5L);
        assertThatThrownBy(() -> store.audit(new AuditQuery(null, null, null, null, null, 2, "!!!")))
                .isInstanceOf(InvalidException.class);
    }

    private static AuditQuery query(String type) {
        return new AuditQuery(type, null, null, null, null, 100, null);
    }

    private static List<String> ids(ListResult page) {
        return page.items().stream().map(Resource::id).toList();
    }
}
