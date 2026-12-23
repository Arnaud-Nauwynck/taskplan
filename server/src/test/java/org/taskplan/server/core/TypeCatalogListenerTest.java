package org.taskplan.server.core;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.taskplan.server.core.TypeCatalog.TypeChange;
import org.taskplan.server.store.memory.InMemoryResourceStore;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/** Type change listeners: replay on registration, one notification per real change, failures isolated. */
class TypeCatalogListenerTest {

    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-12-19T09:00:00Z"), ZoneOffset.UTC);
    private static final ObjectMapper JSON = JsonMapper.builder().build();

    private final ResourceStore store = new InMemoryResourceStore(CLOCK);

    /** A type resource in the root plan; the body is the definition. */
    private static Resource type(String name, String idPattern) {
        ObjectNode body = (ObjectNode) JSON.readTree("{\"idStrategy\":\"name\",\"scope\":\"plan\""
                + (idPattern == null ? "" : ",\"idPattern\":\"" + idPattern + "\"")
                + "}");
        Instant now = CLOCK.instant();
        return new Resource("type", "root", name, 0, now, now, "tester", "tester", null, null, body);
    }

    @Test
    void registrationReplaysCurrentTypesThenFollowsCreateChangeAndDelete() {
        store.create(type("alpha", null));
        TypeCatalog catalog = new TypeCatalog(store);
        catalog.load();
        List<TypeChange> seen = new ArrayList<>();
        catalog.addListener(seen::add);

        assertThat(seen).extracting(TypeChange::name).containsExactly("alpha");
        assertThat(seen.getFirst().removed()).isFalse();

        store.create(type("beta", null));
        assertThat(seen).extracting(TypeChange::name).containsExactly("alpha", "beta");

        store.update(type("alpha", "[a-z]+-[0-9]+"), null);
        assertThat(seen).hasSize(3);
        assertThat(seen.get(2).name()).isEqualTo("alpha");
        assertThat(seen.get(2).definition().idPattern()).isEqualTo("[a-z]+-[0-9]+");

        store.delete(ResourceKey.of(type("beta", null)), null);
        assertThat(seen).hasSize(4);
        assertThat(seen.get(3).name()).isEqualTo("beta");
        assertThat(seen.get(3).removed()).isTrue();
        assertThat(seen.get(3).definition()).isNull();
    }

    @Test
    void rewritingAnIdenticalDefinitionIsNotAChange() {
        store.create(type("alpha", null));
        TypeCatalog catalog = new TypeCatalog(store);
        catalog.load();
        List<TypeChange> seen = new ArrayList<>();
        catalog.addListener(seen::add);

        store.update(type("alpha", null), null);

        assertThat(seen).hasSize(1);
    }

    @Test
    void aFailingListenerDoesNotStopTheOthers() {
        TypeCatalog catalog = new TypeCatalog(store);
        catalog.load();
        catalog.addListener(change -> {
            throw new IllegalStateException("boom");
        });
        List<TypeChange> seen = new ArrayList<>();
        catalog.addListener(seen::add);

        store.create(type("gamma", null));

        assertThat(seen).extracting(TypeChange::name).containsExactly("gamma");
        assertThat(catalog.names()).contains("gamma");
    }

    @Test
    void removalOfAKnownTypeIsReported() {
        TypeCatalog catalog = new TypeCatalog(store);
        catalog.load();
        List<TypeChange> seen = new ArrayList<>();
        catalog.addListener(seen::add);

        store.create(type("delta", null));
        seen.clear();
        assertThat(catalog.contains("delta")).isTrue();

        store.delete(ResourceKey.of(type("delta", null)), null);
        assertThat(seen).hasSize(1);
        assertThat(seen.getFirst().removed()).isTrue();
    }
}
