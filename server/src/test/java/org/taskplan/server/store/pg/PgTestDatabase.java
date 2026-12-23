package org.taskplan.server.store.pg;

import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import java.sql.SQLException;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * The PostgreSQL the store tests run against: the one named by {@code TASKPLAN_TEST_PG_URL} (a JDBC URL, with
 * {@code TASKPLAN_TEST_PG_USER} and {@code TASKPLAN_TEST_PG_PASSWORD}) when set, otherwise one Testcontainers PostgreSQL
 * shared by the test classes; with neither, the tests are skipped. The tests truncate the tables, so only ever point the URL
 * at a disposable database.
 */
final class PgTestDatabase {

    private static PostgreSQLContainer container; // stopped by Testcontainers when the JVM ends

    private PgTestDatabase() {}

    /** A new pool on the migrated test database; the caller closes it. */
    static HikariDataSource open() {
        HikariConfig config = new HikariConfig();
        String url = System.getenv("TASKPLAN_TEST_PG_URL");
        if (url != null) {
            config.setJdbcUrl(url);
            config.setUsername(System.getenv("TASKPLAN_TEST_PG_USER"));
            config.setPassword(System.getenv("TASKPLAN_TEST_PG_PASSWORD"));
        } else {
            PostgreSQLContainer postgres = container();
            config.setJdbcUrl(postgres.getJdbcUrl());
            config.setUsername(postgres.getUsername());
            config.setPassword(postgres.getPassword());
        }
        config.setMaximumPoolSize(16);
        HikariDataSource dataSource = new HikariDataSource(config);
        PgResourceStore.migrate(dataSource);
        return dataSource;
    }

    /** Empties every table: a store opened afterwards starts at revision 0. */
    static void clean(HikariDataSource dataSource) {
        try (var connection = dataSource.getConnection();
                var statement = connection.createStatement()) {
            statement.execute("TRUNCATE resource, id_counter, event, audit");
            statement.execute("UPDATE revision SET value = 0, compacted = 0 WHERE id = 1");
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
    }

    private static synchronized PostgreSQLContainer container() {
        if (container == null) {
            assumeTrue(DockerClientFactory.instance().isDockerAvailable(), "no TASKPLAN_TEST_PG_URL and no Docker");
            container = new PostgreSQLContainer("postgres:17-alpine");
            container.start();
        }
        return container;
    }
}
