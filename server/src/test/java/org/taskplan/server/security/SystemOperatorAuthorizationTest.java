package org.taskplan.server.security;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.taskplan.server.store.file.FileResourceStore;

/** The built-in operators' system principals on the file store, the backend a server runs on (PRD.md, Built-in roles). */
class SystemOperatorAuthorizationTest {

    @TempDir
    Path dir;

    private FileResourceStore store;

    @AfterEach
    void close() {
        if (store != null) {
            store.close();
        }
    }

    @Test
    void operatorsAreAllowedTheirRoleOnAFreshFileStore() {
        store = new FileResourceStore(dir, Clock.systemUTC());
        BuiltinRoles.seed(store, Clock.systemUTC());
        Authorizer authorizer = new Authorizer(store, Set.of());

        assertOperatorRights(authorizer);
    }

    @Test
    void operatorsAreAllowedTheirRoleWhenTheAuthorizerIsBuiltBeforeSeed() {
        store = new FileResourceStore(dir, Clock.systemUTC());
        Authorizer authorizer = new Authorizer(store, Set.of());
        BuiltinRoles.seed(store, Clock.systemUTC());

        assertOperatorRights(authorizer);
    }

    @Test
    void operatorsAreAllowedTheirRoleAfterReopeningTheStore() {
        store = new FileResourceStore(dir, Clock.systemUTC());
        BuiltinRoles.seed(store, Clock.systemUTC());
        store.close();

        store = new FileResourceStore(dir, Clock.systemUTC());
        assertOperatorRights(new Authorizer(store, Set.of()));
    }

    @Test
    void operatorsAreAllowedTheirRoleWhenTheTableWasCompiledBeforeSeed() {
        store = new FileResourceStore(dir, Clock.systemUTC());
        Authorizer authorizer = new Authorizer(store, Set.of());
        assertThat(authorizer.allows(Principal.system(BuiltinRoles.READY_OPERATOR), "task", Verb.LIST))
                .isFalse();

        BuiltinRoles.seed(store, Clock.systemUTC());

        assertOperatorRights(authorizer);
    }

    /**
     * Decisions that start after the seed has returned must allow the operator, even while other threads (the informers
     * relisting at startup) are deciding concurrently with the first compile of the table.
     */
    @Test
    void decisionsAfterSeedAreNotDeniedByAConcurrentCompile() throws Exception {
        Principal ready = Principal.system(BuiltinRoles.READY_OPERATOR);
        for (int round = 0; round < 20; round++) {
            Path roundDir = dir.resolve("round-" + round);
            store = new FileResourceStore(roundDir, Clock.systemUTC());
            Authorizer authorizer = new Authorizer(store, Set.of());
            AtomicBoolean seeded = new AtomicBoolean();
            AtomicInteger deniedAfterSeed = new AtomicInteger();
            AtomicBoolean done = new AtomicBoolean();
            List<Thread> deciders = new ArrayList<>();
            for (int i = 0; i < 4; i++) {
                Thread thread = new Thread(() -> {
                    while (!done.get()) {
                        boolean mustAllow = seeded.get();
                        if (!authorizer.allows(ready, "task", Verb.LIST) && mustAllow) {
                            deniedAfterSeed.incrementAndGet();
                        }
                    }
                });
                deciders.add(thread);
                thread.start();
            }
            BuiltinRoles.seed(store, Clock.systemUTC());
            seeded.set(true);
            Thread.sleep(20);
            done.set(true);
            for (Thread thread : deciders) {
                thread.join();
            }
            assertThat(deniedAfterSeed.get()).as("round %d", round).isZero();
            store.close();
            store = null;
        }
    }

    private static void assertOperatorRights(Authorizer authorizer) {
        Principal ready = Principal.system(BuiltinRoles.READY_OPERATOR);
        Principal dag = Principal.system(BuiltinRoles.DAG_OPERATOR);
        assertThat(authorizer.allows(ready, "task", Verb.LIST)).isTrue();
        assertThat(authorizer.allows(ready, "lease", Verb.LIST)).isTrue();
        assertThat(authorizer.allows(dag, "task", Verb.LIST)).isTrue();
        assertThat(authorizer.allows(dag, "lease", Verb.LIST)).isTrue();
    }
}
