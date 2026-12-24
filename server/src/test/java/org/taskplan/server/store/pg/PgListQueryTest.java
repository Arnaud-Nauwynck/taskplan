package org.taskplan.server.store.pg;

import static org.assertj.core.api.Assertions.assertThat;

import com.zaxxer.hikari.HikariDataSource;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.taskplan.server.core.ListQuery;
import org.taskplan.server.core.ListResult;
import org.taskplan.server.core.Resource;
import org.taskplan.server.core.ResourceStore;
import org.taskplan.server.core.Selectors;
import org.taskplan.server.core.Selectors.FieldSelector;
import org.taskplan.server.core.Selectors.LabelSelector;
import org.taskplan.server.core.Selectors.SortKey;
import org.taskplan.server.core.TextSearch;
import org.taskplan.server.core.TypeDefinition;
import org.taskplan.server.store.memory.InMemoryResourceStore;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * Lists on PostgreSQL: the same pages as the in-memory store on the same data, and plans that use the indexes. See
 * {@link PgTestDatabase} for the database it needs.
 */
class PgListQueryTest {

    private static final Instant T0 = Instant.parse("2026-12-19T09:00:00Z");
    private static final Clock CLOCK = Clock.fixed(T0.plusSeconds(1_000), ZoneOffset.UTC);
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final List<String> PLANS = List.of("proj", "proj.sub", "proj.sub.deep-er", "proj-x", "other");
    private static final List<String> VALUES = List.of(
            "\"open\"",
            "\"done\"",
            "\"Zed\"",
            "\"10\"",
            "10",
            "9",
            "2.5",
            "true",
            "false",
            "null",
            "\"\"",
            "\"" + "x".repeat(3_000) + "\"",
            "\"" + "x".repeat(3_000) + "y\"",
            "[\"a\",\"b\"]",
            "[\"b\"]",
            "[1,2]",
            "[]",
            "{}",
            "\"a b,c\"");

    private static HikariDataSource dataSource;
    private static PgResourceStore store;
    private static ResourceStore reference;

    @BeforeAll
    static void fill() {
        dataSource = PgTestDatabase.open();
        PgTestDatabase.clean(dataSource);
        store = new PgResourceStore(dataSource, CLOCK);
        reference = new InMemoryResourceStore(CLOCK);
        // declared before the writes, so that they go through the indexes
        store.declareIndexes(definition("status", "rank", "tags", "nested.level"));
        store.awaitIndexes();

        Random random = new Random(7);
        for (int i = 0; i < 300; i++) {
            ObjectNode body = JSON.createObjectNode();
            for (String field : List.of("status", "rank", "tags")) {
                if (random.nextInt(6) > 0) {
                    body.set(field, JSON.readTree(VALUES.get(random.nextInt(VALUES.size()))));
                }
            }
            body.putObject("nested").put("level", random.nextInt(4));
            body.put("title", pick(random, "Fix the-parser", "écrire la doc", "parser_tests", "nothing here", "DOC"));
            body.put("secret", pick(random, "parser", "hidden"));
            Map<String, String> labels = random.nextBoolean()
                    ? Map.of("area", pick(random, "api", "ui", "db"))
                    : Map.of("area", pick(random, "api", "ui"), "ready", "true");
            Instant created = T0.plusSeconds(random.nextInt(50));
            Instant expire = switch (random.nextInt(12)) {
                case 0 -> T0; // already expired
                case 1, 2 -> T0.plusSeconds(5_000 + random.nextInt(3));
                default -> null;
            };
            Resource resource = new Resource(
                    "task",
                    PLANS.get(random.nextInt(PLANS.size())),
                    "t" + i,
                    0,
                    created,
                    created,
                    "agent-" + random.nextInt(3),
                    "agent-1",
                    labels,
                    expire,
                    body);
            store.create(resource);
            reference.create(resource);
        }
    }

    @AfterAll
    static void close() throws SQLException {
        if (store != null) {
            store.dropIndexes("task");
            store.awaitIndexes();
            store.close();
        }
        if (dataSource != null) {
            dataSource.close();
        }
    }

    @Test
    void labelSelectorsAndPlansMatchTheReference() {
        for (String labels : List.of(
                "area=api",
                "area!=api",
                "area in (ui,db)",
                "area notin (ui,db)",
                "ready",
                "!ready",
                "area=api,ready")) {
            assertSame(query(Set.of(), false, labels, null, "", 7, null));
        }
        for (Set<String> plans : List.of(
                Set.of("proj"),
                Set.of("proj.sub"),
                Set.of("proj.sub", "other"),
                Set.of("proj-x"),
                Set.of("nope"),
                Set.of("not a plan"))) {
            assertSame(query(plans, false, null, null, "", 7, null));
            assertSame(query(plans, true, null, null, "", 7, null));
        }
    }

    @Test
    void fieldSelectorsMatchTheReference() {
        List<String> values = List.of(
                "open", "10", "9", "2.5", "2.50", "true", "null", "", "a", "1", "{}", "[]", "Zed", "x".repeat(3_000));
        for (String path : List.of("status", "rank", "tags", "nested.level", "absent")) {
            for (String op : List.of("=", "!=", "<", "<=", ">", ">=")) {
                for (String value : values) {
                    assertSame(query(Set.of(), false, null, path + op + Selectors.quote(value), "", 0, null));
                }
            }
            assertSame(query(Set.of(), false, null, path + " in (open,10,2.50,true,\"a b,c\")", "", 0, null));
        }
        for (String selector : List.of(
                "id=t1",
                "id in (t1,t2)",
                "plan!=proj",
                "createdBy=agent-1",
                "createdBy in (agent-0,agent-2)",
                "version>100",
                "version=5.0",
                "version=nan",
                "version!=nan",
                "version in (5,6)",
                "createdTime in (2026-12-19T09:00:20Z,2026-12-19T09:00:21Z)",
                "createdTime>2026-12-19T09:00:20Z",
                "createdTime<=2026-12-19T09:00:20Z",
                "createdTime=2026-12-19T09:00:20.0000001Z",
                "expireTime!=2026-12-19T10:23:20Z",
                "expireTime>2026-12-19T09:00:00Z",
                "status=open,rank>2")) {
            assertSame(query(Set.of(), false, null, selector, "", 0, null));
        }
    }

    @Test
    void sortedPagesMatchTheReference() {
        for (String sort : List.of(
                "",
                "createdTime",
                "-createdTime",
                "status",
                "-status",
                "rank,-createdTime",
                "-nested.level,status",
                "absent",
                "id",
                "-plan",
                "createdBy,-version",
                "expireTime",
                "-expireTime")) {
            for (int limit : List.of(0, 1, 7, 50)) {
                assertSame(query(Set.of(), false, null, null, sort, limit, null));
            }
        }
    }

    @Test
    void fullTextSearchMatchesTheReference() {
        for (String q : List.of("parser", "the parser", "écrire", "doc", "hidden", "absent", "x".repeat(600))) {
            TextSearch search = TextSearch.parse(q, List.of("title"));
            assertSame(query(Set.of(), false, null, null, "-createdTime", 5, search));
            // a comment of t1 completes the terms
            assertSame(query(
                    Set.of(),
                    false,
                    null,
                    null,
                    "",
                    0,
                    search.withRelatedTokens(
                            Map.of("proj/t1", Set.of("hidden", "parser"), "other/t2", Set.of("absent")))));
        }
    }

    @Test
    void listQueriesUseTheIndexes() {
        String indexes = PgTypeIndexes.prefix("task");

        assertThat(store.explain(query(Set.of(), false, null, null, "", 10, null)))
                .contains("resource_created_idx");
        assertThat(store.explain(query(Set.of(), false, "area=api", null, "status", 0, null)))
                .containsAnyOf("resource_labels_idx", indexes);
        assertThat(store.explain(query(Set.of(), false, null, "status=open", "id", 0, null)))
                .contains(indexes);
        assertThat(store.explain(query(Set.of(), false, null, "nested.level>2", "nested.level", 5, null)))
                .contains(indexes);
        assertThat(store.explain(query(Set.of(), false, null, null, "rank", 5, null)))
                .contains(indexes);
    }

    @Test
    void labelPlanAndTextConditionsHaveAnIndexTheyCanUse() throws SQLException {
        // with a handful of rows the planner may prefer the type's btree, so each condition is explained on its own
        assertThat(explain("labels @> '{\"area\":\"api\"}'")).contains("resource_labels_idx");
        assertThat(explain("text2ltree(plan) <@ 'proj.sub'")).contains("resource_plan_tree_idx");
        assertThat(explain("words @> ARRAY['parser']")).contains("resource_words_idx");
    }

    @Test
    void declaringATypeCreatesItsIndexesAndRedeclaringDropsTheOthers() throws SQLException {
        store.declareIndexes(definition("widget", "size", "color"));
        store.awaitIndexes();
        assertThat(indexesOf("widget")).hasSize(4);

        store.declareIndexes(definition("widget", "size", "createdTime"));
        store.awaitIndexes();
        assertThat(indexesOf("widget")).hasSize(2);

        store.dropIndexes("widget");
        store.awaitIndexes();
        assertThat(indexesOf("widget")).isEmpty();
    }

    private static void assertSame(ListQuery query) {
        ListQuery next = query;
        int pages = 0;
        while (true) {
            ListResult expected = reference.list(next);
            ListResult actual = store.list(next);
            assertThat(actual.items())
                    .as("page %d of %s", pages, next.fingerprint())
                    .extracting(Resource::id)
                    .containsExactlyElementsOf(
                            expected.items().stream().map(Resource::id).toList());
            assertThat(actual.continueToken()).as(next.fingerprint()).isEqualTo(expected.continueToken());
            // a few pages of one item are enough to check the token
            if (actual.continueToken() == null || ++pages > 40) {
                return;
            }
            next = new ListQuery(
                    query.type(),
                    query.plans(),
                    query.includeSubPlans(),
                    query.labelSelector(),
                    query.fieldSelector(),
                    query.sort(),
                    query.limit(),
                    actual.continueToken(),
                    query.textSearch());
        }
    }

    private static ListQuery query(
            Set<String> plans,
            boolean subPlans,
            String labels,
            String fields,
            String sort,
            int limit,
            TextSearch search) {
        return new ListQuery(
                "task",
                plans,
                subPlans,
                LabelSelector.parse(labels),
                FieldSelector.parse(fields),
                SortKey.parse(sort),
                limit,
                null,
                search);
    }

    private static String explain(String condition) throws SQLException {
        try (var connection = dataSource.getConnection();
                var statement = connection.createStatement()) {
            statement.execute("SET enable_seqscan = off");
            try (var rows = statement.executeQuery("EXPLAIN SELECT * FROM resource WHERE " + condition)) {
                StringBuilder plan = new StringBuilder();
                while (rows.next()) {
                    plan.append(rows.getString(1)).append('\n');
                }
                return plan.toString();
            } finally {
                statement.execute("RESET enable_seqscan");
            }
        }
    }

    private static List<String> indexesOf(String type) throws SQLException {
        try (var connection = dataSource.getConnection();
                var statement = connection.createStatement();
                var rows = statement.executeQuery("SELECT indexname FROM pg_indexes WHERE tablename = 'resource'")) {
            List<String> names = new ArrayList<>();
            while (rows.next()) {
                if (rows.getString(1).startsWith(PgTypeIndexes.prefix(type))) {
                    names.add(rows.getString(1));
                }
            }
            return names;
        }
    }

    /** The definition of type {@code task}, or of {@code widget} when the first argument is that word. */
    private static TypeDefinition definition(String... args) {
        boolean widget = args[0].equals("widget");
        List<String> fields = List.of(args).subList(widget ? 1 : 0, args.length);
        return new TypeDefinition(
                widget ? "widget" : "task",
                TypeDefinition.IdStrategy.NAME,
                null,
                TypeDefinition.Scope.PLAN,
                null,
                fields,
                List.of("title"),
                List.of(),
                List.of(),
                false);
    }

    private static String pick(Random random, String... choices) {
        return choices[random.nextInt(choices.length)];
    }
}
