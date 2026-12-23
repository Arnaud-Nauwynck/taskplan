package org.taskplan.server.store.pg;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.taskplan.server.core.ApiExceptions.AlreadyExistsException;
import org.taskplan.server.core.ApiExceptions.NotFoundException;
import org.taskplan.server.core.ApiExceptions.VersionConflictException;
import org.taskplan.server.core.ListQuery;
import org.taskplan.server.core.Mutation;
import org.taskplan.server.core.Resource;
import org.taskplan.server.core.ResourceKey;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * CRUD, expiry, id counters and the revision counter of {@link PgResourceStore} against a real PostgreSQL.
 *
 * <p>The database is the one named by {@code TASKPLAN_TEST_PG_URL} (a JDBC URL, with {@code TASKPLAN_TEST_PG_USER} and
 * {@code TASKPLAN_TEST_PG_PASSWORD}) when set, otherwise a Testcontainers PostgreSQL; with neither, the tests are skipped.
 * The tests truncate the tables, so only ever point the URL at a disposable database.
 *
 * <p>The shared contract suite ({@code ResourceStoreContract}) also covers watch, audit and compaction, which arrive with the
 * event outbox (taskplan-rxz.14), so it is not extended here yet.
 */
class PgResourceStoreTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final Instant T0 = Instant.parse("2026-12-19T09:00:00Z");

    private static PostgreSQLContainer container;
    private static HikariDataSource dataSource;

    private final MutableClock clock = new MutableClock();
    private PgResourceStore store;

    @BeforeAll
    static void migrateOnce() {
        HikariConfig config = new HikariConfig();
        String url = System.getenv("TASKPLAN_TEST_PG_URL");
        if (url != null) {
            config.setJdbcUrl(url);
            config.setUsername(System.getenv("TASKPLAN_TEST_PG_USER"));
            config.setPassword(System.getenv("TASKPLAN_TEST_PG_PASSWORD"));
        } else {
            assumeTrue(DockerClientFactory.instance().isDockerAvailable(), "no TASKPLAN_TEST_PG_URL and no Docker");
            container = new PostgreSQLContainer("postgres:17-alpine");
            container.start();
            config.setJdbcUrl(container.getJdbcUrl());
            config.setUsername(container.getUsername());
            config.setPassword(container.getPassword());
        }
        config.setMaximumPoolSize(16);
        dataSource = new HikariDataSource(config);
        PgResourceStore.migrate(dataSource);
    }

    @AfterAll
    static void closePool() {
        if (dataSource != null) {
            dataSource.close();
        }
        if (container != null) {
            container.stop();
        }
    }

    @BeforeEach
    void cleanTables() {
        // Each test starts from an empty store at revision 0.
        try (var connection = dataSource.getConnection();
                var statement = connection.createStatement()) {
            statement.execute("TRUNCATE resource, id_counter");
            statement.execute("UPDATE revision SET value = 0 WHERE id = 1");
        } catch (java.sql.SQLException e) {
            throw new IllegalStateException(e);
        }
        store = new PgResourceStore(dataSource, clock);
    }

    @Test
    void migrationsAreIdempotent() {
        PgResourceStore.migrate(dataSource);
        assertThat(store.currentRevision()).isZero();
    }

    @Test
    void createThenGetReturnsTheStoredResourceWithAssignedVersion() {
        Resource created = store.create(res("task", "proj", "2026-12-19:1", "{\"title\":\"a\"}", null));

        assertThat(created.version()).isEqualTo(1);
        assertThat(store.get(key("task", "proj", "2026-12-19:1"))).contains(created);
        assertThat(store.currentRevision()).isEqualTo(1);
    }

    @Test
    void labelsOwnersAndFinalizersRoundTrip() {
        Resource input = new Resource(
                "task",
                "proj",
                "t1",
                0,
                T0,
                T0,
                "agent-1",
                "agent-1",
                Map.of("state", "ready"),
                null,
                (ObjectNode) JSON.readTree("{\"title\":\"a\",\"n\":3}"),
                List.of(new org.taskplan.server.core.OwnerReference("epic", "e1")),
                List.of("gc.taskplan/orphan"),
                null);
        Resource created = store.create(input);

        Resource read = store.get(key("task", "proj", "t1")).orElseThrow();
        assertThat(read).isEqualTo(created);
        assertThat(read.labels()).containsExactlyEntriesOf(Map.of("state", "ready"));
        assertThat(read.body().get("n").intValue()).isEqualTo(3);
    }

    @Test
    void getOfAnAbsentKeyIsEmpty() {
        assertThat(store.get(key("task", "proj", "nope"))).isEmpty();
    }

    @Test
    void theSameIdInAnotherPlanIsAnotherResource() {
        Resource first = store.create(res("task", "proj", "t1", "{}", null));
        assertThat(store.get(key("task", "other", "t1"))).isEmpty();

        Resource second = store.create(res("task", "other", "t1", "{}", null));
        assertThat(store.withId("task", "t1")).containsExactlyInAnyOrder(first, second);

        store.delete(key("task", "other", "t1"), second.version());
        assertThat(store.withId("task", "t1")).containsExactly(first);
    }

    @Test
    void createOnALiveKeyFailsWithAlreadyExists() {
        store.create(res("task", "proj", "t1", "{}", null));

        assertThatThrownBy(() -> store.create(res("task", "proj", "t1", "{}", null)))
                .isInstanceOf(AlreadyExistsException.class);
        assertThat(store.currentRevision()).isEqualTo(1);
    }

    @Test
    void updateChecksTheExpectedVersionAndBumpsTheRevision() {
        Resource created = store.create(res("task", "proj", "t1", "{\"title\":\"a\"}", null));

        Resource updated = store.update(res("task", "proj", "t1", "{\"title\":\"b\"}", null), created.version());

        assertThat(updated.version()).isEqualTo(2);
        assertThat(store.get(key("task", "proj", "t1"))
                        .orElseThrow()
                        .body()
                        .get("title")
                        .stringValue())
                .isEqualTo("b");
        assertThatThrownBy(() -> store.update(res("task", "proj", "t1", "{}", null), 1L))
                .isInstanceOf(VersionConflictException.class);
        assertThatThrownBy(() -> store.update(res("task", "proj", "missing", "{}", null), null))
                .isInstanceOf(NotFoundException.class);
    }

    @Test
    void deleteRemovesTheRowAndChecksTheVersion() {
        Resource created = store.create(res("task", "proj", "t1", "{}", null));
        ResourceKey key = key("task", "proj", "t1");

        assertThatThrownBy(() -> store.delete(key, created.version() + 1)).isInstanceOf(VersionConflictException.class);
        store.delete(key, created.version());

        assertThat(store.get(key)).isEmpty();
        assertThat(store.currentRevision()).isEqualTo(2);
    }

    @Test
    void batchCommitsAllOrNothing() {
        store.create(res("task", "proj", "t1", "{}", null));

        assertThatThrownBy(() -> store.commit(List.of(
                        new Mutation.Create(res("task", "proj", "t2", "{}", null)),
                        new Mutation.Create(res("task", "proj", "t1", "{}", null)))))
                .isInstanceOf(AlreadyExistsException.class);

        assertThat(store.get(key("task", "proj", "t2"))).isEmpty();
        assertThat(store.currentRevision()).isEqualTo(1);
    }

    @Test
    void batchRevisionsFollowTheMutationOrder() {
        List<Resource> results = store.commit(List.of(
                new Mutation.Create(res("task", "proj", "t1", "{}", null)),
                new Mutation.Create(res("task", "proj", "t2", "{}", null))));

        assertThat(results).extracting(Resource::version).containsExactly(1L, 2L);
        assertThat(store.currentRevision()).isEqualTo(2);
    }

    @Test
    void expiredResourcesAreAbsentAndCanBeReplaced() {
        Instant expire = T0.plus(Duration.ofMinutes(5));
        store.create(res("lease", "proj", "l1", "{}", expire));
        ResourceKey key = key("lease", "proj", "l1");

        assertThat(store.get(key)).isPresent();
        clock.advance(Duration.ofMinutes(5));
        assertThat(store.get(key)).isEmpty();
        assertThat(store.expired()).extracting(Resource::id).containsExactly("l1");
        assertThat(store.expiredUnder(key)).isPresent();

        Resource replacement = store.create(res("lease", "proj", "l1", "{}", null));
        assertThat(store.get(key)).contains(replacement);
        assertThat(store.expired()).isEmpty();
    }

    @Test
    void expireMutationRemovesOnlyExpiredResources() {
        store.create(res("lease", "proj", "l1", "{}", T0.plus(Duration.ofMinutes(5))));
        Resource stored = store.get(key("lease", "proj", "l1")).orElseThrow();

        assertThatThrownBy(
                        () -> store.commit(List.of(new Mutation.Expire(key("lease", "proj", "l1"), stored.version()))))
                .isInstanceOf(VersionConflictException.class);

        clock.advance(Duration.ofMinutes(5));
        store.commit(List.of(new Mutation.Expire(key("lease", "proj", "l1"), stored.version())));
        assertThat(store.expiredUnder(key("lease", "proj", "l1"))).isEmpty();
    }

    @Test
    void listFiltersByPlanAndSubPlansAndPagesInOrder() {
        store.create(res("task", "a", "t1", "{}", null));
        store.create(res("task", "a.b", "t2", "{}", null));
        store.create(res("task", "c", "t3", "{}", null));

        ListQuery subPlans = new ListQuery("task", java.util.Set.of("a"), true, null, null, List.of(), 0, null);
        assertThat(store.list(subPlans).items()).extracting(Resource::id).containsExactly("t1", "t2");

        ListQuery exact = new ListQuery("task", java.util.Set.of("a"), false, null, null, List.of(), 0, null);
        assertThat(store.list(exact).items()).extracting(Resource::id).containsExactly("t1");

        ListQuery firstPage = new ListQuery("task", null, false, null, null, List.of(), 2, null);
        var page = store.list(firstPage);
        assertThat(page.items()).hasSize(2);
        assertThat(page.continueToken()).isNotNull();
        assertThat(store.list(new ListQuery("task", null, false, null, null, List.of(), 2, page.continueToken()))
                        .items())
                .hasSize(1);
    }

    @Test
    void dayIdsCountPerDayFromOne() {
        LocalDate day = LocalDate.of(2026, 12, 19);

        assertThat(store.nextDayId(day)).isEqualTo("2026-12-19:1");
        assertThat(store.nextDayId(day)).isEqualTo("2026-12-19:2");
        assertThat(store.nextDayId(LocalDate.of(2026, 12, 20))).isEqualTo("2026-12-20:1");
    }

    @Test
    void concurrentWritersGetGapFreeRevisionsInCommitOrder() throws Exception {
        int writers = 32;
        ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor();
        try {
            List<Future<Resource>> futures = new ArrayList<>();
            for (int i = 0; i < writers; i++) {
                String id = "t" + i;
                Callable<Resource> write = () -> store.create(res("task", "proj", id, "{}", null));
                futures.add(pool.submit(write));
            }
            List<Long> versions = new ArrayList<>();
            for (Future<Resource> future : futures) {
                versions.add(future.get().version());
            }
            assertThat(versions)
                    .containsExactlyInAnyOrderElementsOf(java.util.stream.LongStream.rangeClosed(1, writers)
                            .boxed()
                            .toList());
            assertThat(store.currentRevision()).isEqualTo(writers);
        } finally {
            pool.close();
        }
    }

    private static ResourceKey key(String type, String plan, String id) {
        return new ResourceKey(type, plan, id);
    }

    private static Resource res(String type, String plan, String id, String bodyJson, Instant expire) {
        return new Resource(type, plan, id, 0, T0, T0, "agent-1", "agent-1", Map.of(), expire, (ObjectNode)
                JSON.readTree(bodyJson));
    }

    /** Clock whose time the test moves forward explicitly. */
    private static final class MutableClock extends Clock {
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
}
