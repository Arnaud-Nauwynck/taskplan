package org.taskplan.server.admission;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;
import org.junit.jupiter.api.Test;
import org.taskplan.server.admission.AdmissionHook.Phase;
import org.taskplan.server.core.ApiExceptions.AdmissionDeniedException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

class AdmissionChainTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    /** A hook whose behaviour is a function of the request; records every call it receives. */
    static final class FakeHook implements AdmissionHook {
        private final String name;
        private final AdmissionHook.Phase phase;
        private final int order;
        private final Function<AdmissionRequest, AdmissionResponse> behaviour;
        final List<AdmissionRequest> requests = new ArrayList<>();

        FakeHook(
                String name,
                AdmissionHook.Phase phase,
                int order,
                Function<AdmissionRequest, AdmissionResponse> behaviour) {
            this.name = name;
            this.phase = phase;
            this.order = order;
            this.behaviour = behaviour;
        }

        @Override
        public String name() {
            return name;
        }

        @Override
        public AdmissionHook.Phase phase() {
            return phase;
        }

        @Override
        public int order() {
            return order;
        }

        @Override
        public AdmissionResponse review(AdmissionRequest request) {
            requests.add(request);
            return behaviour.apply(request);
        }
    }

    private static FakeHook allowing(String name, Phase phase, int order) {
        return new FakeHook(name, phase, order, r -> AdmissionResponse.allow());
    }

    private static ArrayNode patch(String json) {
        return (ArrayNode) JSON.readTree(json);
    }

    private static AdmissionRequest create(ObjectNode object, boolean dryRun) {
        return new AdmissionRequest(
                "uid-1",
                AdmissionRequest.Verb.CREATE,
                "task",
                "proj",
                "2026-12-22:1",
                "anonymous",
                object,
                null,
                dryRun);
    }

    private static ObjectNode object(String json) {
        return (ObjectNode) JSON.readTree(json);
    }

    @Test
    void mutatingHooksRunInOrderOfOrderThenName() {
        List<String> seen = new ArrayList<>();
        AdmissionChain chain = new AdmissionChain(
                List.of(logging("b-late", 20, seen), logging("b-early", 10, seen), logging("a-early", 10, seen)));

        chain.admit(create(object("{}"), false), node -> {});

        assertThat(seen).containsExactly("a-early", "b-early", "b-late");
    }

    private static FakeHook logging(String name, int order, List<String> seen) {
        return new FakeHook(name, AdmissionHook.Phase.MUTATING, order, r -> {
            seen.add(name);
            return AdmissionResponse.allow();
        });
    }

    @Test
    void eachMutatingHookSeesThePatchOfTheHooksBeforeIt() {
        FakeHook first = new FakeHook(
                "first",
                AdmissionHook.Phase.MUTATING,
                1,
                r -> AdmissionResponse.allow(patch("[{\"op\":\"add\",\"path\":\"/defaulted\",\"value\":\"yes\"}]")));
        FakeHook second = new FakeHook("second", AdmissionHook.Phase.MUTATING, 2, r -> {
            assertThat(r.object().get("defaulted").stringValue()).isEqualTo("yes");
            return AdmissionResponse.allow(patch("[{\"op\":\"replace\",\"path\":\"/title\",\"value\":\"norm\"}]"));
        });
        AdmissionChain chain = new AdmissionChain(List.of(second, first));

        ObjectNode admitted = chain.admit(create(object("{\"title\":\"raw\"}"), false), node -> {});

        assertThat(admitted.get("title").stringValue()).isEqualTo("norm");
        assertThat(admitted.get("defaulted").stringValue()).isEqualTo("yes");
    }

    @Test
    void schemaCheckRunsAfterMutationOnTheMutatedObject() {
        FakeHook mutate = new FakeHook(
                "fill",
                AdmissionHook.Phase.MUTATING,
                0,
                r -> AdmissionResponse.allow(patch("[{\"op\":\"add\",\"path\":\"/title\",\"value\":\"filled\"}]")));
        AdmissionChain chain = new AdmissionChain(List.of(mutate));
        List<String> schemaSaw = new ArrayList<>();

        chain.admit(
                create(object("{}"), false),
                node -> schemaSaw.add(node.get("title").stringValue()));

        assertThat(schemaSaw).containsExactly("filled");
    }

    @Test
    void schemaFailureStopsTheChainBeforeValidatingHooks() {
        FakeHook validating = allowing("validating", AdmissionHook.Phase.VALIDATING, 0);
        AdmissionChain chain = new AdmissionChain(List.of(validating));

        assertThatThrownBy(() -> chain.admit(create(object("{}"), false), node -> {
                    throw new IllegalStateException("schema says no");
                }))
                .isInstanceOf(IllegalStateException.class);
        assertThat(validating.requests).isEmpty();
    }

    @Test
    void mutatingRejectionStopsTheChainAndNamesTheHook() {
        FakeHook deny =
                new FakeHook("no-forbidden", AdmissionHook.Phase.MUTATING, 0, r -> AdmissionResponse.deny("not here"));
        FakeHook after = allowing("after", AdmissionHook.Phase.MUTATING, 1);
        AdmissionChain chain = new AdmissionChain(List.of(deny, after));

        assertThatThrownBy(() -> chain.admit(create(object("{}"), false), node -> {}))
                .isInstanceOfSatisfying(AdmissionDeniedException.class, e -> {
                    assertThat(e.status()).isEqualTo(403);
                    assertThat(e.getMessage()).isEqualTo("not here");
                    assertThat(e.properties()).containsEntry("hook", "no-forbidden");
                });
        assertThat(after.requests).isEmpty();
    }

    @Test
    void anyValidatingRejectionBlocksTheWriteWithTheHookCode() {
        FakeHook ok = allowing("ok", AdmissionHook.Phase.VALIDATING, 0);
        FakeHook invalid = new FakeHook(
                "title-length", AdmissionHook.Phase.VALIDATING, 0, r -> AdmissionResponse.deny(422, "title too long"));
        AdmissionChain chain = new AdmissionChain(List.of(ok, invalid));

        assertThatThrownBy(() -> chain.admit(create(object("{\"title\":\"x\"}"), false), node -> {}))
                .isInstanceOfSatisfying(AdmissionDeniedException.class, e -> {
                    assertThat(e.status()).isEqualTo(422);
                    assertThat(e.properties()).containsEntry("hook", "title-length");
                    assertThat(e.getMessage()).isEqualTo("title too long");
                });
    }

    @Test
    void validatingHooksSeeTheMutatedObjectAndAllRunEvenAfterARejection() {
        FakeHook mutate = new FakeHook(
                "stamp",
                AdmissionHook.Phase.MUTATING,
                0,
                r -> AdmissionResponse.allow(patch("[{\"op\":\"add\",\"path\":\"/stamp\",\"value\":1}]")));
        FakeHook first = new FakeHook("first", AdmissionHook.Phase.VALIDATING, 0, r -> AdmissionResponse.deny("a"));
        FakeHook second = allowing("second", AdmissionHook.Phase.VALIDATING, 0);
        AdmissionChain chain = new AdmissionChain(List.of(mutate, first, second));

        assertThatThrownBy(() -> chain.admit(create(object("{}"), false), node -> {}))
                .isInstanceOf(AdmissionDeniedException.class);
        assertThat(second.requests).hasSize(1);
        assertThat(second.requests.getFirst().object().get("stamp").asInt()).isEqualTo(1);
    }

    @Test
    void dryRunReachesTheHooksFlaggedAndReturnsTheAdmittedObject() {
        FakeHook mutate = new FakeHook(
                "stamp",
                AdmissionHook.Phase.MUTATING,
                0,
                r -> AdmissionResponse.allow(patch("[{\"op\":\"add\",\"path\":\"/stamp\",\"value\":\"s\"}]")));
        AdmissionChain chain = new AdmissionChain(List.of(mutate));

        ObjectNode admitted = chain.admit(create(object("{\"title\":\"x\"}"), true), node -> {});

        assertThat(admitted.get("stamp").stringValue()).isEqualTo("s");
        assertThat(mutate.requests.getFirst().dryRun()).isTrue();
    }

    @Test
    void hooksGetCopiesSoTheyCannotChangeTheCandidate() {
        FakeHook vandal = new FakeHook("vandal", AdmissionHook.Phase.VALIDATING, 0, r -> {
            r.object().put("title", "changed");
            return AdmissionResponse.allow();
        });
        AdmissionChain chain = new AdmissionChain(List.of(vandal));
        ObjectNode candidate = object("{\"title\":\"kept\"}");

        ObjectNode admitted = chain.admit(create(candidate, false), node -> {});

        assertThat(admitted.get("title").stringValue()).isEqualTo("kept");
        assertThat(candidate.get("title").stringValue()).isEqualTo("kept");
    }

    @Test
    void deleteHasNoObjectAndReturnsNull() {
        FakeHook seen = allowing("seen", AdmissionHook.Phase.VALIDATING, 0);
        AdmissionChain chain = new AdmissionChain(List.of(seen));
        AdmissionRequest delete = new AdmissionRequest(
                "uid-2",
                AdmissionRequest.Verb.DELETE,
                "task",
                "proj",
                "2026-12-22:1",
                "anonymous",
                null,
                object("{\"title\":\"gone\"}"),
                false);

        ObjectNode admitted = chain.admit(delete, node -> {
            throw new AssertionError("no schema check on delete");
        });

        assertThat(admitted).isNull();
        assertThat(seen.requests.getFirst().object()).isNull();
        assertThat(seen.requests.getFirst().oldObject().get("title").stringValue())
                .isEqualTo("gone");
    }

    @Test
    void duplicateHookNamesAreRejected() {
        assertThatThrownBy(() -> new AdmissionChain(List.of(
                        allowing("same", AdmissionHook.Phase.MUTATING, 0),
                        allowing("same", AdmissionHook.Phase.VALIDATING, 0))))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("same");
    }

    @Test
    void invalidPatchFromAHookIsAnErrorNamingTheHook() {
        FakeHook broken = new FakeHook(
                "broken",
                AdmissionHook.Phase.MUTATING,
                0,
                r -> AdmissionResponse.allow(patch("[{\"op\":\"remove\",\"path\":\"/missing\"}]")));
        AdmissionChain chain = new AdmissionChain(List.of(broken));

        assertThatThrownBy(() -> chain.admit(create(object("{}"), false), node -> {}))
                .isInstanceOfSatisfying(AdmissionDeniedException.class, e -> {
                    assertThat(e.status()).isEqualTo(500);
                    assertThat(e.properties()).containsEntry("hook", "broken");
                });
    }

    @Test
    void jsonPatchCoversTheRfc6902Operations() {
        FakeHook ops = new FakeHook(
                "ops",
                AdmissionHook.Phase.MUTATING,
                0,
                r -> AdmissionResponse.allow(patch("["
                        + "{\"op\":\"add\",\"path\":\"/list/-\",\"value\":\"c\"},"
                        + "{\"op\":\"add\",\"path\":\"/list/0\",\"value\":\"a\"},"
                        + "{\"op\":\"copy\",\"from\":\"/title\",\"path\":\"/copied\"},"
                        + "{\"op\":\"move\",\"from\":\"/old\",\"path\":\"/new~1key\"},"
                        + "{\"op\":\"test\",\"path\":\"/title\",\"value\":\"t\"}"
                        + "]")));
        AdmissionChain chain = new AdmissionChain(List.of(ops));

        ObjectNode admitted =
                chain.admit(create(object("{\"title\":\"t\",\"list\":[\"b\"],\"old\":1}"), false), node -> {});

        assertThat(admitted.get("list").toString()).isEqualTo("[\"a\",\"b\",\"c\"]");
        assertThat(admitted.get("copied").stringValue()).isEqualTo("t");
        assertThat(admitted.get("new/key").asInt()).isEqualTo(1);
        assertThat(admitted.has("old")).isFalse();
    }

    @Test
    void failingTestOperationIsAnError() {
        FakeHook test = new FakeHook(
                "test-op",
                AdmissionHook.Phase.MUTATING,
                0,
                r -> AdmissionResponse.allow(patch("[{\"op\":\"test\",\"path\":\"/title\",\"value\":\"other\"}]")));
        AdmissionChain chain = new AdmissionChain(List.of(test));

        assertThatThrownBy(() -> chain.admit(create(object("{\"title\":\"t\"}"), false), node -> {}))
                .isInstanceOf(AdmissionDeniedException.class);
    }

    @Test
    void patchPathsKeepTheirEscapes() {
        FakeHook escaped = new FakeHook(
                "escaped",
                AdmissionHook.Phase.MUTATING,
                0,
                r -> AdmissionResponse.allow(patch("["
                        + "{\"op\":\"add\",\"path\":\"/a~1b/c\",\"value\":1},"
                        + "{\"op\":\"replace\",\"path\":\"/m~0n/c\",\"value\":2},"
                        + "{\"op\":\"remove\",\"path\":\"/a~1b/d\"}"
                        + "]")));
        AdmissionChain chain = new AdmissionChain(List.of(escaped));

        ObjectNode admitted = chain.admit(create(object("{\"a/b\":{\"d\":0},\"m~n\":{\"c\":0}}"), false), node -> {});

        assertThat(admitted).isEqualTo(object("{\"a/b\":{\"c\":1},\"m~n\":{\"c\":2}}"));
    }

    @Test
    void noHooksLeavesTheObjectAsItWas() {
        JsonNode before = object("{\"title\":\"x\"}");
        ObjectNode admitted = AdmissionChain.none().admit(create(object("{\"title\":\"x\"}"), false), node -> {});

        assertThat(admitted).isEqualTo(before);
    }
}
