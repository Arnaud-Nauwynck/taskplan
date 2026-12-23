package org.taskplan.server.admission.builtin;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.taskplan.server.admission.AdmissionChain;
import org.taskplan.server.admission.AdmissionHook;
import org.taskplan.server.admission.AdmissionRequest;
import org.taskplan.server.admission.AdmissionResponse;
import org.taskplan.server.core.Resource;
import org.taskplan.server.core.ResourceStore;
import org.taskplan.server.core.TypeCatalog;
import org.taskplan.server.security.Authorizer;
import org.taskplan.server.security.BuiltinRoles;
import org.taskplan.server.security.Principal;
import org.taskplan.server.security.Principal.PrincipalKind;
import org.taskplan.server.security.Principals;
import org.taskplan.server.store.memory.InMemoryResourceStore;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/** The built-in hooks of the {@code comment} type (PRD.md, Built-in type: comment). */
class CommentHooksTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final Instant NOW = Instant.parse("2026-12-22T10:00:00Z");
    private static final Principal ALICE = Principal.user("alice");
    private static final Principal BOB = Principal.user("bob");
    private static final Principal PLANNER = new Principal(PrincipalKind.USER, "planner", Set.of());
    private static final Principal ADMIN = Principal.user(Authorizer.BREAK_GLASS_ADMIN);

    private final ResourceStore store = new InMemoryResourceStore(Clock.systemUTC());
    private final Authorizer authorizer = seededAuthorizer();
    private final CommentTaskLabelHook labelHook = new CommentTaskLabelHook();
    private final CommentAuthorCheckHook authorHook = new CommentAuthorCheckHook(authorizer);

    private Authorizer seededAuthorizer() {
        BuiltinRoles.seed(store, Clock.systemUTC());
        store.create(new Resource(
                "role-binding",
                TypeCatalog.ROOT_PLAN,
                "bind-planner",
                0,
                NOW,
                NOW,
                "test",
                "test",
                Map.of(),
                null,
                binding(PrincipalKind.USER, "planner", BuiltinRoles.PLANNER)));
        return new Authorizer(store, Set.of(ADMIN));
    }

    private static ObjectNode binding(PrincipalKind kind, String subject, String role) {
        ObjectNode body = JSON.createObjectNode();
        body.putArray("subjects").addObject().put("kind", kind.prefix()).put("name", subject);
        body.put("roleRef", role);
        return body;
    }

    private static ObjectNode json(String text) {
        return (ObjectNode) JSON.readTree(text);
    }

    private static AdmissionRequest request(
            AdmissionRequest.Verb verb, String user, ObjectNode object, ObjectNode old) {
        return new AdmissionRequest("uid", verb, "comment", "proj", "2026-12-22:1", user, object, old, false);
    }

    /** Runs a create through the real chain with the label hook alone; returns the object as it would be stored. */
    private ObjectNode admit(ObjectNode object) {
        AdmissionChain chain = new AdmissionChain(List.of(labelHook));
        return chain.admit(request(AdmissionRequest.Verb.CREATE, "user:alice", object, null), stored -> {});
    }

    private AdmissionResponse reviewAs(Principal principal, AdmissionRequest request) {
        return Principals.runAs(principal, () -> authorHook.review(request));
    }

    private static final String OLD =
            "{\"task\":\"2026-12-22:7\",\"kind\":\"comment\",\"body\":\"first\",\"createdBy\":\"user:alice\"}";

    @Test
    void labelHookIsMutatingAndSetsTheTaskLabelAndDefaultKind() {
        assertThat(labelHook.phase()).isEqualTo(AdmissionHook.Phase.MUTATING);
        ObjectNode applied = admit(json("{\"task\":\"2026-12-22:7\",\"body\":\"hi\"}"));
        assertThat(applied.get("kind").stringValue()).isEqualTo("comment");
        assertThat(applied.get("labels").get("task").stringValue()).isEqualTo("2026-12-22:7");
    }

    @Test
    void labelHookOverridesAClientSuppliedLabelAndKeepsTheOtherLabels() {
        ObjectNode object = json("{\"task\":\"2026-12-22:7\",\"kind\":\"context\",\"body\":\"x\","
                + "\"labels\":{\"task\":\"2026-12-22:99\",\"team\":\"core\"}}");
        ObjectNode applied = admit(object);
        assertThat(applied.get("labels").get("task").stringValue()).isEqualTo("2026-12-22:7");
        assertThat(applied.get("labels").get("team").stringValue()).isEqualTo("core");
        assertThat(applied.get("kind").stringValue()).isEqualTo("context");
    }

    @Test
    void createIsNeverBlockedByTheAuthorCheck() {
        AdmissionRequest create = request(
                AdmissionRequest.Verb.CREATE, "user:bob", json("{\"task\":\"2026-12-22:7\",\"body\":\"hi\"}"), null);
        assertThat(reviewAs(BOB, create).allowed()).isTrue();
    }

    @Test
    void authorMayEditTheBody() {
        AdmissionRequest edit = request(
                AdmissionRequest.Verb.REPLACE,
                "user:alice",
                json("{\"task\":\"2026-12-22:7\",\"kind\":\"comment\",\"body\":\"second\"}"),
                json(OLD));
        assertThat(reviewAs(ALICE, edit).allowed()).isTrue();
    }

    @Test
    void otherAgentCannotEditTheBodyWith409() {
        AdmissionRequest edit = request(
                AdmissionRequest.Verb.PATCH,
                "user:bob",
                json(
                        "{\"task\":\"2026-12-22:7\",\"kind\":\"comment\",\"body\":\"hijacked\",\"createdBy\":\"user:alice\"}"),
                json(OLD));
        AdmissionResponse response = reviewAs(BOB, edit);
        assertThat(response.allowed()).isFalse();
        assertThat(response.code()).isEqualTo(409);
    }

    @Test
    void adminMayEditAnotherAuthorsBody() {
        AdmissionRequest edit = request(
                AdmissionRequest.Verb.PATCH,
                "user:admin",
                json("{\"task\":\"2026-12-22:7\",\"kind\":\"comment\",\"body\":\"moderated\"}"),
                json(OLD));
        assertThat(reviewAs(ADMIN, edit).allowed()).isTrue();
    }

    @Test
    void plannerWithoutAdminRightsCannotEditAnotherAuthorsBody() {
        AdmissionRequest edit = request(
                AdmissionRequest.Verb.REPLACE,
                "user:planner",
                json("{\"task\":\"2026-12-22:7\",\"kind\":\"comment\",\"body\":\"nope\"}"),
                json(OLD));
        assertThat(reviewAs(PLANNER, edit).code()).isEqualTo(409);
    }

    @Test
    void changingKindOrTaskIsRejectedWith422() {
        AdmissionRequest changeKind = request(
                AdmissionRequest.Verb.PATCH,
                "user:alice",
                json("{\"task\":\"2026-12-22:7\",\"kind\":\"context\",\"body\":\"first\"}"),
                json(OLD));
        AdmissionResponse kindResponse = reviewAs(ALICE, changeKind);
        assertThat(kindResponse.allowed()).isFalse();
        assertThat(kindResponse.code()).isEqualTo(422);
        assertThat(kindResponse.message()).contains("kind");

        AdmissionRequest changeTask = request(
                AdmissionRequest.Verb.PATCH,
                "user:alice",
                json("{\"task\":\"2026-12-22:8\",\"kind\":\"comment\",\"body\":\"first\"}"),
                json(OLD));
        assertThat(reviewAs(ALICE, changeTask).code()).isEqualTo(422);
    }

    @Test
    void onlyAuthorOrAdminMayDelete() {
        AdmissionRequest delete = request(AdmissionRequest.Verb.DELETE, "user:bob", null, json(OLD));
        AdmissionResponse denied = reviewAs(BOB, delete);
        assertThat(denied.allowed()).isFalse();
        assertThat(denied.code()).isEqualTo(403);
        assertThat(reviewAs(ALICE, request(AdmissionRequest.Verb.DELETE, "user:alice", null, json(OLD)))
                        .allowed())
                .isTrue();
        assertThat(reviewAs(ADMIN, request(AdmissionRequest.Verb.DELETE, "user:admin", null, json(OLD)))
                        .allowed())
                .isTrue();
    }

    @Test
    void inProcessWritesWithoutACurrentPrincipalAreNotChecked() {
        AdmissionRequest edit =
                request(AdmissionRequest.Verb.PATCH, "user:bob", json("{\"body\":\"system\"}"), json(OLD));
        assertThat(authorHook.review(edit).allowed()).isTrue();
    }
}
