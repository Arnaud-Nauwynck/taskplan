package org.taskplan.server.store.pg;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.zaxxer.hikari.HikariDataSource;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.stream.LongStream;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.taskplan.server.core.ApiExceptions.GoneException;
import org.taskplan.server.core.AuditQuery;
import org.taskplan.server.core.Event;
import org.taskplan.server.core.Resource;
import org.taskplan.server.watch.WatchFilter;
import org.taskplan.server.watch.WatchHub;
import org.taskplan.server.watch.WatchItem;
import org.taskplan.server.watch.WatchSubscription;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/** Two server instances on one database: each has its own pool, store and event tailer. */
class PgTwoInstancesTest {

    private static final Instant T0 = Instant.parse("2026-12-19T09:00:00Z");
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private static HikariDataSource dataSourceA;
    private static HikariDataSource dataSourceB;

    private PgResourceStore a;
    private PgResourceStore b;

    @BeforeAll
    static void openDatabase() {
        dataSourceA = PgTestDatabase.open();
        dataSourceB = PgTestDatabase.open();
    }

    @AfterAll
    static void closeDatabase() {
        if (dataSourceA != null) {
            dataSourceA.close();
        }
        if (dataSourceB != null) {
            dataSourceB.close();
        }
    }

    @BeforeEach
    void openStores() {
        PgTestDatabase.clean(dataSourceA);
        a = new PgResourceStore(dataSourceA, Clock.fixed(T0, ZoneOffset.UTC));
        b = new PgResourceStore(dataSourceB, Clock.fixed(T0, ZoneOffset.UTC));
    }

    @AfterEach
    void closeStores() {
        a.close();
        b.close();
    }

    @Test
    void aWatcherSeesTheWritesOfTheOtherInstance() throws Exception {
        List<Event> seen = Collections.synchronizedList(new ArrayList<>());
        b.watch(0, seen::add);

        a.create(task("t1"));
        a.create(task("t2"));

        awaitSize(seen, 2);
        assertThat(seen).extracting(Event::version).containsExactly(1L, 2L);
        assertThat(seen).extracting(event -> event.key().id()).containsExactly("t1", "t2");
    }

    @Test
    void concurrentWritesOnBothInstancesReachBothWatchersInRevisionOrder() throws Exception {
        List<Event> seenByA = Collections.synchronizedList(new ArrayList<>());
        List<Event> seenByB = Collections.synchronizedList(new ArrayList<>());
        a.watch(0, seenByA::add);
        b.watch(0, seenByB::add);
        int perWriter = 50;

        try (ExecutorService pool = Executors.newFixedThreadPool(4)) {
            List<Future<?>> writers = new ArrayList<>();
            for (int w = 0; w < 4; w++) {
                int writer = w;
                PgResourceStore store = w % 2 == 0 ? a : b;
                writers.add(pool.submit(() -> {
                    for (int i = 0; i < perWriter; i++) {
                        store.create(task("t" + writer + "-" + i));
                    }
                }));
            }
            for (Future<?> writer : writers) {
                writer.get();
            }
        }

        List<Long> all = LongStream.rangeClosed(1, 4L * perWriter).boxed().toList();
        awaitSize(seenByA, all.size());
        awaitSize(seenByB, all.size());
        assertThat(seenByA).extracting(Event::version).containsExactlyElementsOf(all);
        assertThat(seenByB).extracting(Event::version).containsExactlyElementsOf(all);
    }

    @Test
    void compactionOnOneInstanceMakesOldWatchesGoneOnTheOther() {
        a.create(task("t1"));
        a.create(task("t2"));

        a.compact(1);

        assertThatThrownBy(() -> b.watch(0, event -> {})).isInstanceOf(GoneException.class);
        List<Event> seen = new ArrayList<>();
        b.watch(1, seen::add).close();
        assertThat(seen).extracting(Event::version).containsExactly(2L);
    }

    @Test
    void aWatcherThatFellBehindCompactionIsToldAndItsWatchesAreClosed() throws Exception {
        List<Event> seen = Collections.synchronizedList(new ArrayList<>());
        List<Long> gone = Collections.synchronizedList(new ArrayList<>());
        CountDownLatch stalled = new CountDownLatch(1);
        CountDownLatch resume = new CountDownLatch(1);
        // holds up the delivery of B on the first event, as an outage would
        b.watch(
                0,
                event -> {
                    seen.add(event);
                    stalled.countDown();
                    try {
                        resume.await(20, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                },
                gone::add);
        try (WatchHub hub = new WatchHub(b, 100)) {
            WatchSubscription watch = hub.subscribe(0, WatchFilter.ofType("task"), 100);
            a.create(task("t1"));
            assertThat(stalled.await(20, TimeUnit.SECONDS)).isTrue();
            a.create(task("t2"));
            a.create(task("t3"));
            a.compact(3);
            a.create(task("t4"));
            resume.countDown();

            awaitSize(seen, 2);
            assertThat(seen).extracting(Event::version).containsExactly(1L, 4L);
            assertThat(gone).containsExactly(3L);
            WatchItem item = watch.next(Duration.ofSeconds(5));
            while (!(item instanceof WatchItem.Closed)) {
                item = watch.next(Duration.ofSeconds(5));
            }
            long resumeFrom = ((WatchItem.Closed) item).resumeFrom();
            assertThatThrownBy(() -> hub.requireResumable(resumeFrom)).isInstanceOf(GoneException.class);
        }
    }

    @Test
    void retentionCompactsOnlyOldEventsAndKeepsTheAudit() {
        a.create(task("old"));
        PgResourceStore later =
                new PgResourceStore(dataSourceB, Clock.fixed(T0.plus(Duration.ofHours(2)), ZoneOffset.UTC));
        try (later) {
            later.create(task("recent"));

            later.compactOlderThan(Duration.ofHours(1));

            assertThatThrownBy(() -> later.watch(0, event -> {})).isInstanceOf(GoneException.class);
            List<Event> seen = new ArrayList<>();
            later.watch(1, seen::add);
            assertThat(seen).extracting(event -> event.key().id()).containsExactly("recent");
            assertThat(later.audit(new AuditQuery(null, null, null, null, null, 10, null))
                            .items())
                    .hasSize(2);
        }
    }

    @Test
    void retentionByRevisionsKeepsTheNewestOnes() {
        a.create(task("first"));
        a.create(task("second"));
        a.create(task("third"));

        a.compactBeyond(0); // no limit
        a.watch(0, event -> {}).close();
        a.compactBeyond(2);

        assertThatThrownBy(() -> a.watch(0, event -> {})).isInstanceOf(GoneException.class);
        List<Event> seen = new ArrayList<>();
        a.watch(1, seen::add).close();
        assertThat(seen).extracting(event -> event.key().id()).containsExactly("second", "third");
    }

    @Test
    void auditRecordsGoToMonthlyPartitions() {
        a.create(task("december"));
        try (PgResourceStore january =
                new PgResourceStore(dataSourceB, Clock.fixed(T0.plus(Duration.ofDays(20)), ZoneOffset.UTC))) {
            january.create(task("january"));
        }

        try (var connection = dataSourceA.getConnection();
                var statement = connection.createStatement();
                var rows = statement.executeQuery("SELECT tableoid::regclass::text FROM audit ORDER BY revision")) {
            List<String> partitions = new ArrayList<>();
            while (rows.next()) {
                partitions.add(rows.getString(1));
            }
            assertThat(partitions).containsExactly("audit_y2026m12", "audit_y2027m01");
        } catch (java.sql.SQLException e) {
            throw new IllegalStateException(e);
        }
    }

    private static void awaitSize(List<Event> events, int size) throws InterruptedException {
        long deadline = System.nanoTime() + Duration.ofSeconds(20).toNanos();
        while (events.size() < size && System.nanoTime() < deadline) {
            Thread.sleep(20);
        }
        assertThat(events).hasSize(size);
    }

    private static Resource task(String id) {
        return new Resource(
                "task", "proj", id, 0, T0, T0, "agent-1", "agent-1", null, null, (ObjectNode) JSON.readTree("{}"));
    }
}
