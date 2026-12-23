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

    /** Whether there is a database to test against: {@code TASKPLAN_TEST_PG_URL} is set or Docker is available. */
    static boolean isAvailable() {
        return System.getenv("TASKPLAN_TEST_PG_URL") != null
                || DockerClientFactory.instance().isDockerAvailable();
    }

    /** A new pool on the migrated test database; the caller closes it. */
    static HikariDataSource open() {
        HikariConfig config = new HikariConfig();
        config.setJdbcUrl(url());
        config.setUsername(username());
        config.setPassword(password());
        config.setMaximumPoolSize(16);
        HikariDataSource dataSource = new HikariDataSource(config);
        PgResourceStore.migrate(dataSource);
        return dataSource;
    }

    static String url() {
        String url = System.getenv("TASKPLAN_TEST_PG_URL");
        return url != null ? url : container().getJdbcUrl();
    }

    static String username() {
        return System.getenv("TASKPLAN_TEST_PG_URL") != null
                ? System.getenv("TASKPLAN_TEST_PG_USER")
                : container().getUsername();
    }

    static String password() {
        return System.getenv("TASKPLAN_TEST_PG_URL") != null
                ? System.getenv("TASKPLAN_TEST_PG_PASSWORD")
                : container().getPassword();
    }

    /** Empties every table: a store opened afterwards starts at revision 0. */
    static void clean(HikariDataSource dataSource) {
        try (var connection = dataSource.getConnection();
                var statement = connection.createStatement()) {
            statement.execute("TRUNCATE resource, id_counter, event, audit, idempotency_record, server_secret");
            statement.execute("UPDATE revision SET value = 0, compacted = 0 WHERE id = 1");
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
    }

    private static synchronized PostgreSQLContainer container() {
        if (container == null) {
            assumeTrue(isAvailable(), "no TASKPLAN_TEST_PG_URL and no Docker");
            container = new PostgreSQLContainer("postgres:17-alpine");
            container.start();
        }
        return container;
    }
}
