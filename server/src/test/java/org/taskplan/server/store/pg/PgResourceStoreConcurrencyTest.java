package org.taskplan.server.store.pg;

import com.zaxxer.hikari.HikariDataSource;
import java.time.Clock;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.taskplan.server.core.ResourceStore;
import org.taskplan.server.store.ResourceStoreConcurrencyContract;

/** The concurrency contract suite on the PostgreSQL backend; see {@link PgTestDatabase} for the database it needs. */
class PgResourceStoreConcurrencyTest extends ResourceStoreConcurrencyContract {

    private static HikariDataSource dataSource;

    @BeforeAll
    static void openDatabase() {
        dataSource = PgTestDatabase.open();
    }

    @AfterAll
    static void closeDatabase() {
        if (dataSource != null) {
            dataSource.close();
        }
    }

    @Override
    protected ResourceStore newStore(Clock clock) {
        PgTestDatabase.clean(dataSource);
        return new PgResourceStore(dataSource, clock);
    }

    @Override
    protected void release(ResourceStore store) {
        ((PgResourceStore) store).close();
    }
}
