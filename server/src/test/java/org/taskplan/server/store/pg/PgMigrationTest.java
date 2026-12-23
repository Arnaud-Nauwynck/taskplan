package org.taskplan.server.store.pg;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import java.sql.SQLException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;
import tools.jackson.databind.json.JsonMapper;

/**
 * The migrations of a database that already holds resources, in a schema of its own so that they start from an old version. See
 * {@link PgTestDatabase} for the database it needs.
 */
class PgMigrationTest {

    private static final String SCHEMA = "migration_test";
    private static final JsonMapper JSON = JsonMapper.builder().build();

    /** Texts on which a database locale and the store's tokenizer can disagree, and a few they agree on. */
    private static final List<String> TEXTS = List.of(
            "Fix the-parser_tests, v2.5!",
            "écrire la doc",
            "e\u0301crire", // decomposed: the accent is a combining mark
            "ΟΔΟΣ ΣΟΦΙΑΣ", // final sigma
            "İstanbul",
            "हिन्दी भाषा", // vowel signs are marks
            "x² ½ Ⅻ Ⓐ",
            "a𝐀b 𠀋", // supplementary characters
            "x".repeat(500) + " " + "y".repeat(501),
            "");

    private static HikariDataSource dataSource;

    @BeforeAll
    static void connect() {
        assumeTrue(PgTestDatabase.isAvailable(), "no PostgreSQL to test against");
        HikariConfig config = new HikariConfig();
        config.setJdbcUrl(PgTestDatabase.url());
        config.setUsername(PgTestDatabase.username());
        config.setPassword(PgTestDatabase.password());
        config.addDataSourceProperty("currentSchema", SCHEMA + ",public");
        dataSource = new HikariDataSource(config);
    }

    @BeforeEach
    void createEmptySchema() {
        JdbcClient jdbc = JdbcClient.create(dataSource);
        jdbc.sql("DROP SCHEMA IF EXISTS " + SCHEMA + " CASCADE").update();
        jdbc.sql("CREATE SCHEMA " + SCHEMA).update();
    }

    @AfterAll
    static void dropSchema() {
        if (dataSource != null) {
            JdbcClient.create(dataSource)
                    .sql("DROP SCHEMA IF EXISTS " + SCHEMA + " CASCADE")
                    .update();
            dataSource.close();
        }
    }

    /** A database already past V4 holds words that the earlier tokenizer split at supplementary-plane letters. */
    @Test
    void wordsSplitAtSupplementaryLettersAreRecomputed() {
        Flyway.configure()
                .dataSource(dataSource)
                .locations(PgResourceStore.MIGRATIONS)
                .javaMigrations(new V4__RecomputeWords())
                .target("5")
                .load()
                .migrate();
        JdbcClient jdbc = JdbcClient.create(dataSource);
        jdbc.sql("INSERT INTO resource (type, id, plan, version, created_time, updated_time, created_by,"
                        + " updated_by, body, words) VALUES ('task', 't1', 'proj', 1, now(), now(), 'a', 'a',"
                        + " CAST(:body AS jsonb), '{a,b}')")
                .param("body", JSON.createObjectNode().put("title", "a𝐀b 𠀋").toString())
                .update();

        PgResourceStore.migrate(dataSource);

        assertThat(jdbc.sql("SELECT array_to_string(words, ' ') FROM resource")
                        .query(String.class)
                        .single())
                .isEqualTo("a𝐀b 𠀋");
    }

    @Test
    void wordsOfExistingRowsAreThoseOfTheStore() throws SQLException {
        Flyway.configure()
                .dataSource(dataSource)
                .locations(PgResourceStore.MIGRATIONS)
                .target("2")
                .load()
                .migrate();
        JdbcClient jdbc = JdbcClient.create(dataSource);
        Map<String, String> expected = new LinkedHashMap<>();
        // more rows than one batch of the recomputation
        for (int i = 0; i < 1_203; i++) {
            var body = JSON.createObjectNode();
            body.put("title", TEXTS.get(i % TEXTS.size()));
            body.putObject("nested").putArray("list").add("item" + i).add(i).add(true);
            String id = "t" + i;
            jdbc.sql("INSERT INTO resource (type, id, plan, version, created_time, updated_time, created_by,"
                            + " updated_by, body) VALUES ('task', :id, 'proj', 1, now(), now(), 'a', 'a',"
                            + " CAST(:body AS jsonb))")
                    .param("id", id)
                    .param("body", body.toString())
                    .update();
            expected.put(id, PgResourceStore.words(body));
        }

        PgResourceStore.migrate(dataSource);

        Map<String, String> actual = new LinkedHashMap<>();
        jdbc.sql("SELECT id, array_to_string(words, ' ') FROM resource").query(row -> {
            actual.put(row.getString(1), row.getString(2));
        });
        assertThat(actual.keySet()).containsExactlyInAnyOrderElementsOf(expected.keySet());
        expected.forEach((id, words) -> assertThat(List.of(actual.get(id).split(" ")))
                .as("words of %s", id)
                .containsExactlyInAnyOrder(words.split(" ")));
    }
}
