package org.taskplan.server.store.pg;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.taskplan.server.TestDataDir;
import org.taskplan.server.core.ResourceStore;
import org.taskplan.server.core.TypeCatalog;

/**
 * The server starts on the PostgreSQL backend when {@code taskplan.store.backend} says so: it migrates the database, the
 * built-in types are in the store, and the admin snapshot answers the current revision. The context is closed after the
 * class, since the other PostgreSQL tests truncate the same database. Without a database the class is disabled: an
 * assumption raised by the property suppliers would fail the context load instead of skipping.
 */
@EnabledIf(
        value = "org.taskplan.server.store.pg.PgTestDatabase#isAvailable",
        disabledReason = "no TASKPLAN_TEST_PG_URL and no Docker")
@SpringBootTest
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class PgBackendContextTest {

    @DynamicPropertySource
    static void backend(DynamicPropertyRegistry registry) {
        TestDataDir.register(registry);
        registry.add("taskplan.store.backend", () -> "postgresql");
        registry.add("taskplan.store.postgres.url", PgTestDatabase::url);
        registry.add("taskplan.store.postgres.username", PgTestDatabase::username);
        registry.add("taskplan.store.postgres.password", PgTestDatabase::password);
    }

    @Autowired
    ResourceStore store;

    @Autowired
    TypeCatalog types;

    @Test
    void theServerRunsOnThePostgresqlStore() {
        assertThat(store).isInstanceOf(PgResourceStore.class);
        assertThat(types.contains("task")).isTrue();
        assertThat(store.currentRevision()).isPositive();
        assertThat(store.snapshot()).isEqualTo(store.currentRevision());
    }
}
