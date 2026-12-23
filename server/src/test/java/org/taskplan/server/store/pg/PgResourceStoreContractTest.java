package org.taskplan.server.store.pg;

import com.zaxxer.hikari.HikariDataSource;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.taskplan.server.core.ResourceStore;
import org.taskplan.server.store.ResourceStoreContract;

/** The storage contract suite on the PostgreSQL backend; see {@link PgTestDatabase} for the database it needs. */
class PgResourceStoreContractTest extends ResourceStoreContract {

    private static HikariDataSource dataSource;
    private final List<PgResourceStore> stores = new ArrayList<>();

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

    @AfterEach
    void closeStores() {
        stores.forEach(PgResourceStore::close);
    }

    @Override
    protected ResourceStore newStore(Clock clock) {
        PgTestDatabase.clean(dataSource);
        PgResourceStore store = new PgResourceStore(dataSource, clock);
        stores.add(store);
        return store;
    }
}
