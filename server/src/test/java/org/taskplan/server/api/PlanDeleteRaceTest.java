package org.taskplan.server.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.spy;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.taskplan.server.admission.AdmissionHookRegistry;
import org.taskplan.server.core.ApiExceptions.PlanNotEmptyException;
import org.taskplan.server.core.Plans;
import org.taskplan.server.core.Resource;
import org.taskplan.server.core.ResourceStore;
import org.taskplan.server.core.TypeCatalog;
import org.taskplan.server.security.Authorizer;
import org.taskplan.server.store.memory.InMemoryResourceStore;
import tools.jackson.databind.json.JsonMapper;

/** A sub-plan created between the emptiness check of a plan delete and its commit. */
class PlanDeleteRaceTest {

    private final ResourceStore store = spy(new InMemoryResourceStore(Clock.systemUTC()));
    private final Plans plans = new Plans(store, new TypeCatalog(store));
    private PlanController controller;

    @BeforeEach
    void setUp() {
        // a delete uses no id generator, idempotency records or api keys
        controller = new PlanController(
                store,
                null,
                new TypeCatalog(store),
                plans,
                Clock.systemUTC(),
                null,
                new AdmissionHookRegistry(store, List.of()),
                null,
                new Authorizer(store, Set.of()));
        store.create(plan("race"));
        AtomicBoolean created = new AtomicBoolean();
        doAnswer(invocation -> {
                    if (created.compareAndSet(false, true)) {
                        store.create(plan("race.late"));
                    }
                    return invocation.callRealMethod();
                })
                .when(store)
                .commit(anyList(), any());
    }

    @Test
    void thePlanIsKeptWhenSomethingWasCreatedInIt() {
        assertThatThrownBy(() -> controller.delete("race", false)).isInstanceOf(PlanNotEmptyException.class);

        assertThat(plans.find("race")).isPresent();
        assertThat(plans.find("race.late")).isPresent();
    }

    @Test
    void aCascadeGoesOnToDeleteWhatWasCreated() {
        assertThat(controller.delete("race", true).getStatusCode().value()).isEqualTo(202);

        assertThat(plans.find("race")).get().matches(Resource::isDeleting);
    }

    private static Resource plan(String id) {
        Instant now = Instant.now();
        return new Resource(
                Plans.TYPE,
                id,
                id,
                0,
                now,
                now,
                "user:test",
                "user:test",
                Map.of(),
                null,
                JsonMapper.builder().build().createObjectNode());
    }
}
