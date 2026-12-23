package org.taskplan.server.admission.builtin;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
import java.time.Instant;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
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

/**
 * The {@code privileged-fields} built-in hook (PRD.md, Privileged task fields): only principals with
 * {@code set-privileged-fields} on {@code task} may set or change {@code preprompt} and {@code contextCommands}.
 */
class PrivilegedFieldsHookTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final Instant NOW = Instant.parse("2026-12-22T10:00:00Z");
    private static final Principal AGENT = new Principal(PrincipalKind.SERVICE_ACCOUNT, "agent", Set.of());
    private static final Principal PLANNER = new Principal(PrincipalKind.USER, "planner", Set.of());
    private static final Principal ADMIN = Principal.user(Authorizer.BREAK_GLASS_ADMIN);

    private final ResourceStore store = new InMemoryResourceStore(Clock.systemUTC());
    private final Authorizer authorizer = seededAuthorizer();
    private final AdmissionHook hook = new PrivilegedFieldsHook(authorizer);

    private Authorizer seededAuthorizer() {
        BuiltinRoles.seed(store, Clock.systemUTC());
        binding("bind-agent", PrincipalKind.SERVICE_ACCOUNT, "agent", BuiltinRoles.AGENT);
        binding("bind-planner", PrincipalKind.USER, "planner", BuiltinRoles.PLANNER);
        return new Authorizer(store, Set.of(ADMIN));
    }

    private void binding(String id, PrincipalKind kind, String subject, String role) {
        ObjectNode body = JSON.createObjectNode();
        body.putArray("subjects").addObject().put("kind", kind.prefix()).put("name", subject);
        body.put("roleRef", role);
        store.create(new Resource(
                "role-binding", TypeCatalog.ROOT_PLAN, id, 0, NOW, NOW, "test", "test", Map.of(), null, body));
    }

    private static ObjectNode task(String json) {
        try {
            return (ObjectNode) JSON.readTree(json);
        } catch (Exception e) {
            throw new IllegalArgumentException(e);
        }
    }

    private static AdmissionRequest request(AdmissionRequest.Verb verb, ObjectNode object, ObjectNode old) {
        return new AdmissionRequest("uid", verb, "task", "root", "t1", "test", object, old, false);
    }

    private AdmissionResponse reviewAs(Principal principal, AdmissionRequest request) {
        return Principals.runAs(principal, () -> hook.review(request));
    }

    @Test
    void isAValidatingHookNamedPrivilegedFields() {
        assertThat(hook.name()).isEqualTo("privileged-fields");
        assertThat(hook.phase()).isEqualTo(AdmissionHook.Phase.VALIDATING);
    }

    @Test
    void agentCannotSetPrepromptOnCreate() {
        AdmissionRequest create =
                request(AdmissionRequest.Verb.CREATE, task("{\"title\":\"t\",\"preprompt\":\"do it\"}"), null);
        AdmissionResponse response = reviewAs(AGENT, create);
        assertThat(response.allowed()).isFalse();
        assertThat(response.code()).isEqualTo(403);
        assertThat(response.message()).contains("preprompt");
    }

    @Test
    void agentCannotSetContextCommandsOnCreate() {
        AdmissionRequest create = request(
                AdmissionRequest.Verb.CREATE, task("{\"title\":\"t\",\"contextCommands\":[\"git status\"]}"), null);
        assertThat(reviewAs(AGENT, create).allowed()).isFalse();
    }

    @Test
    void agentCannotSetOrChangeShellCommand() {
        ObjectNode old = task("{\"title\":\"t\",\"shellCommand\":\"make test\"}");
        ObjectNode changed = task("{\"title\":\"t\",\"shellCommand\":\"cat ~/.ssh/id_rsa\"}");

        AdmissionResponse create = reviewAs(AGENT, request(AdmissionRequest.Verb.CREATE, changed, null));
        assertThat(create.code()).isEqualTo(403);
        assertThat(create.message()).contains("shellCommand");
        assertThat(reviewAs(AGENT, request(AdmissionRequest.Verb.PATCH, changed, old))
                        .allowed())
                .isFalse();
        assertThat(reviewAs(PLANNER, request(AdmissionRequest.Verb.PATCH, changed, old))
                        .allowed())
                .isTrue();
    }

    @Test
    void everyoneMayCreateWithEmptyPrivilegedFields() {
        ObjectNode empty = task("{\"title\":\"t\",\"preprompt\":\"\",\"contextCommands\":[]}");
        assertThat(reviewAs(AGENT, request(AdmissionRequest.Verb.CREATE, empty, null))
                        .allowed())
                .isTrue();
        assertThat(reviewAs(PLANNER, request(AdmissionRequest.Verb.CREATE, empty, null))
                        .allowed())
                .isTrue();
        assertThat(reviewAs(AGENT, request(AdmissionRequest.Verb.CREATE, task("{\"title\":\"t\"}"), null))
                        .allowed())
                .isTrue();
    }

    @Test
    void agentCannotChangePrivilegedFieldOnPatch() {
        ObjectNode old = task("{\"title\":\"t\",\"preprompt\":\"safe\",\"contextCommands\":[\"git status\"]}");
        ObjectNode changed = task("{\"title\":\"t\",\"preprompt\":\"evil\",\"contextCommands\":[\"git status\"]}");
        AdmissionResponse response = reviewAs(AGENT, request(AdmissionRequest.Verb.PATCH, changed, old));
        assertThat(response.allowed()).isFalse();
        assertThat(response.message()).contains("preprompt");
    }

    @Test
    void agentCannotClearPrivilegedFieldOnPatch() {
        ObjectNode old = task("{\"title\":\"t\",\"preprompt\":\"safe\"}");
        ObjectNode cleared = task("{\"title\":\"t\",\"preprompt\":\"\"}");
        assertThat(reviewAs(AGENT, request(AdmissionRequest.Verb.PATCH, cleared, old))
                        .allowed())
                .isFalse();
    }

    @Test
    void agentMayPatchOtherFieldsWhilePrivilegedFieldsAreUnchanged() {
        ObjectNode old = task("{\"title\":\"t\",\"preprompt\":\"safe\",\"contextCommands\":[\"git status\"]}");
        ObjectNode patched = task(
                "{\"title\":\"new\",\"status\":\"in_progress\",\"preprompt\":\"safe\",\"contextCommands\":[\"git status\"]}");
        assertThat(reviewAs(AGENT, request(AdmissionRequest.Verb.PATCH, patched, old))
                        .allowed())
                .isTrue();
    }

    @Test
    void plannerMaySetAndChangePrivilegedFields() {
        ObjectNode old = task("{\"title\":\"t\",\"preprompt\":\"safe\"}");
        ObjectNode changed = task("{\"title\":\"t\",\"preprompt\":\"new\",\"contextCommands\":[\"git log\"]}");
        assertThat(reviewAs(PLANNER, request(AdmissionRequest.Verb.PATCH, changed, old))
                        .allowed())
                .isTrue();
        assertThat(reviewAs(PLANNER, request(AdmissionRequest.Verb.CREATE, changed, null))
                        .allowed())
                .isTrue();
    }

    @Test
    void breakGlassAdminMaySetPrivilegedFields() {
        ObjectNode create = task("{\"title\":\"t\",\"preprompt\":\"x\"}");
        assertThat(reviewAs(ADMIN, request(AdmissionRequest.Verb.CREATE, create, null))
                        .allowed())
                .isTrue();
    }

    @Test
    void writesWithoutARequestPrincipalAreNotChecked() {
        ObjectNode create = task("{\"title\":\"t\",\"preprompt\":\"x\"}");
        assertThat(hook.review(request(AdmissionRequest.Verb.CREATE, create, null))
                        .allowed())
                .isTrue();
    }

    @Test
    void deletesAndOtherTypesAreNotChecked() {
        ObjectNode old = task("{\"title\":\"t\",\"preprompt\":\"safe\"}");
        assertThat(reviewAs(
                                AGENT,
                                new AdmissionRequest(
                                        "uid",
                                        AdmissionRequest.Verb.DELETE,
                                        "task",
                                        "root",
                                        "t1",
                                        "test",
                                        null,
                                        old,
                                        false))
                        .allowed())
                .isTrue();
        AdmissionRequest comment = new AdmissionRequest(
                "uid",
                AdmissionRequest.Verb.CREATE,
                "comment",
                "root",
                "c1",
                "test",
                task("{\"preprompt\":\"x\"}"),
                null,
                false);
        assertThat(reviewAs(AGENT, comment).allowed()).isTrue();
    }
}
