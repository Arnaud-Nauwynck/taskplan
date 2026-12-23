package org.taskplan.server.store.pg;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.zaxxer.hikari.HikariDataSource;
import java.time.Clock;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.taskplan.server.core.ListQuery;
import org.taskplan.server.core.Selectors.FieldSelector;
import org.taskplan.server.core.Selectors.LabelSelector;
import org.taskplan.server.core.Selectors.SortKey;
import org.taskplan.server.core.TextSearch;
import org.taskplan.server.core.TypeDefinition;

/**
 * The plans PostgreSQL chooses by itself, without {@code enable_seqscan=off}, on a table large enough for a sequential
 * scan to be the worse choice. See {@link PgTestDatabase} for the database it needs.
 */
class PgIndexPlanTest {

    private static HikariDataSource dataSource;
    private static PgResourceStore store;

    @BeforeAll
    static void fill() {
        assumeTrue(PgTestDatabase.isAvailable(), "no PostgreSQL to test against");
        dataSource = PgTestDatabase.open();
        PgTestDatabase.clean(dataSource);
        store = new PgResourceStore(dataSource, Clock.systemUTC());
        store.declareIndexes(new TypeDefinition(
                "task",
                TypeDefinition.IdStrategy.NAME,
                null,
                TypeDefinition.Scope.PLAN,
                null,
                List.of("status"),
                List.of("title"),
                List.of(),
                List.of(),
                false));
        store.awaitIndexes();
        JdbcClient jdbc = JdbcClient.create(dataSource);
        // 50 000 tasks in 500 plans; one in 5 000 has the rare label, status and word
        jdbc.sql("INSERT INTO resource (type, id, plan, version, created_time, updated_time, created_by, updated_by,"
                        + " labels, body, words)"
                        + " SELECT 'task', 't' || i, 'p' || (i % 500), 1, now() - make_interval(secs => i), now(),"
                        + " 'a', 'a',"
                        + " jsonb_build_object('area', CASE WHEN i % 5000 = 0 THEN 'rare' ELSE 'common' END),"
                        + " jsonb_build_object('status', CASE WHEN i % 5000 = 0 THEN 'rare' ELSE 'common' END),"
                        + " ARRAY[CASE WHEN i % 5000 = 0 THEN 'rare' ELSE 'common' END]"
                        + " FROM generate_series(1, 50000) AS i")
                .update();
        jdbc.sql("ANALYZE resource").update();
    }

    @AfterAll
    static void close() {
        if (store != null) {
            store.dropIndexes("task");
            store.awaitIndexes();
            store.close();
        }
        if (dataSource != null) {
            PgTestDatabase.clean(dataSource);
            dataSource.close();
        }
    }

    @Test
    void thePlannerChoosesTheIndexes() {
        assertThat(explain(Set.of(), null, null, "", 10, null)).contains("resource_created_idx");
        assertThat(explain(Set.of(), "area=rare", null, "", 0, null)).contains("resource_labels_idx");
        // one plan: the primary key (type, plan, id) serves it as well as resource_plan_idx, but the plan must be part
        // of the index condition, not a filter on every row of the type
        assertThat(explain(Set.of("p7"), null, null, "", 0, null))
                .containsPattern("Index Cond: .*plan = 'p7'")
                .containsAnyOf("resource_pkey", "resource_plan_idx");
        assertThat(explainWithSubPlans("p7")).contains("resource_plan_tree_idx");
        assertThat(explain(Set.of(), null, "status=rare", "", 0, null)).contains(PgTypeIndexes.prefix("task"));
        assertThat(explain(Set.of(), null, null, "", 0, TextSearch.parse("rare", List.of("title"))))
                .contains("resource_words_idx");
    }

    private static String explainWithSubPlans(String plan) {
        return store.explain(
                new ListQuery(
                        "task",
                        Set.of(plan),
                        true,
                        LabelSelector.parse(null),
                        FieldSelector.parse(null),
                        SortKey.parse(""),
                        0,
                        null,
                        null),
                true);
    }

    private static String explain(
            Set<String> plans, String labels, String fields, String sort, int limit, TextSearch search) {
        return store.explain(
                new ListQuery(
                        "task",
                        plans,
                        false,
                        LabelSelector.parse(labels),
                        FieldSelector.parse(fields),
                        SortKey.parse(sort),
                        limit,
                        null,
                        search),
                true);
    }
}
