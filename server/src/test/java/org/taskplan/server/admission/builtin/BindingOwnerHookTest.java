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

/** The {@code binding-owner} built-in hook (PRD.md, Actors and execution modes): only {@code bind} sets task.workspace. */
class BindingOwnerHookTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final Instant NOW = Instant.parse("2026-12-22T10:00:00Z");
    private static final Principal AGENT = new Principal(PrincipalKind.SERVICE_ACCOUNT, "agent", Set.of());
    private static final Principal SCHEDULER = new Principal(PrincipalKind.SYSTEM, "scheduler", Set.of());
    private static final Principal RUNNER = new Principal(PrincipalKind.SERVICE_ACCOUNT, "runner-ws1", Set.of());
    private static final Principal OTHER_RUNNER = new Principal(PrincipalKind.SERVICE_ACCOUNT, "runner-ws2", Set.of());
    private static final Principal PLANNER = new Principal(PrincipalKind.USER, "planner", Set.of());
    private static final Principal ADMIN = Principal.user(Authorizer.BREAK_GLASS_ADMIN);

    private final ResourceStore store = new InMemoryResourceStore(Clock.systemUTC());
    private final Authorizer authorizer = seededAuthorizer();
    private final AdmissionHook hook = new BindingOwnerHook(store, authorizer);

    private Authorizer seededAuthorizer() {
        BuiltinRoles.seed(store, Clock.systemUTC());
        binding("bind-scheduler", PrincipalKind.SYSTEM, "scheduler", BuiltinRoles.SCHEDULER);
        binding("bind-agent", PrincipalKind.SERVICE_ACCOUNT, "agent", BuiltinRoles.AGENT);
        binding("bind-runner-ws1", PrincipalKind.SERVICE_ACCOUNT, "runner-ws1", BuiltinRoles.RUNNER);
        binding("bind-runner-ws2", PrincipalKind.SERVICE_ACCOUNT, "runner-ws2", BuiltinRoles.RUNNER);
        binding("bind-planner", PrincipalKind.USER, "planner", BuiltinRoles.PLANNER);
        // the workspace lease of ws1 is held by its runner
        workspaceLease("ws1", RUNNER);
        return new Authorizer(store, Set.of(ADMIN));
    }

    private void binding(String id, PrincipalKind kind, String subject, String role) {
        ObjectNode body = JSON.createObjectNode();
        body.putArray("subjects").addObject().put("kind", kind.prefix()).put("name", subject);
        body.put("roleRef", role);
        store.create(new Resource(
                "role-binding", TypeCatalog.ROOT_PLAN, id, 0, NOW, NOW, "test", "test", Map.of(), null, body));
    }

    private void workspaceLease(String workspace, Principal holder) {
        ObjectNode body = JSON.createObjectNode();
        body.put("resourceType", "workspace");
        body.put("holder", holder.id());
        store.create(new Resource(
                "workspace",
                TypeCatalog.ROOT_PLAN,
                workspace,
                0,
                NOW,
                NOW,
                "test",
                "test",
                Map.of(),
                null,
                JSON.createObjectNode()));
        store.create(new Resource(
                "lease", TypeCatalog.ROOT_PLAN, workspace, 0, NOW, NOW, "test", "test", Map.of(), null, body));
    }

    @Test
    void runnerMayClearTheBindingOfASubPlanTask() {
        AdmissionRequest unbind = new AdmissionRequest(
                "uid",
                AdmissionRequest.Verb.PATCH,
                "task",
                "proj.sub",
                "t1",
                "test",
                task("{\"title\":\"t\"}"),
                task("{\"title\":\"t\",\"workspace\":\"ws1\"}"),
                false);
        assertThat(reviewAs(RUNNER, unbind).allowed()).isTrue();
        assertThat(reviewAs(OTHER_RUNNER, unbind).allowed()).isFalse();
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
    void isAValidatingHookNamedBindingOwner() {
        assertThat(hook.name()).isEqualTo("binding-owner");
        assertThat(hook.phase()).isEqualTo(AdmissionHook.Phase.VALIDATING);
    }

    @Test
    void agentCannotSetWorkspaceOnCreate() {
        AdmissionRequest create =
                request(AdmissionRequest.Verb.CREATE, task("{\"title\":\"t\",\"workspace\":\"ws1\"}"), null);
        AdmissionResponse response = reviewAs(AGENT, create);
        assertThat(response.allowed()).isFalse();
        assertThat(response.code()).isEqualTo(403);
    }

    @Test
    void agentCannotSetWorkspaceOnPatch() {
        ObjectNode old = task("{\"title\":\"t\"}");
        ObjectNode bound = task("{\"title\":\"t\",\"workspace\":\"ws1\"}");
        assertThat(reviewAs(AGENT, request(AdmissionRequest.Verb.PATCH, bound, old))
                        .allowed())
                .isFalse();
    }

    @Test
    void agentCannotChangeOrClearWorkspaceOnPatch() {
        ObjectNode old = task("{\"title\":\"t\",\"workspace\":\"ws1\"}");
        assertThat(reviewAs(
                                AGENT,
                                request(
                                        AdmissionRequest.Verb.PATCH,
                                        task("{\"title\":\"t\",\"workspace\":\"ws2\"}"),
                                        old))
                        .allowed())
                .isFalse();
        assertThat(reviewAs(AGENT, request(AdmissionRequest.Verb.PATCH, task("{\"title\":\"t\"}"), old))
                        .allowed())
                .isFalse();
    }

    @Test
    void agentMayPatchOtherFieldsWhileWorkspaceIsUnchanged() {
        ObjectNode old = task("{\"title\":\"t\",\"workspace\":\"ws1\"}");
        ObjectNode patched = task("{\"title\":\"new\",\"status\":\"in_progress\",\"workspace\":\"ws1\"}");
        assertThat(reviewAs(AGENT, request(AdmissionRequest.Verb.PATCH, patched, old))
                        .allowed())
                .isTrue();
        assertThat(reviewAs(
                                AGENT,
                                request(
                                        AdmissionRequest.Verb.PATCH,
                                        task("{\"title\":\"x\"}"),
                                        task("{\"title\":\"t\"}")))
                        .allowed())
                .isTrue();
    }

    @Test
    void schedulerMayBindAndRebind() {
        ObjectNode old = task("{\"title\":\"t\"}");
        assertThat(reviewAs(
                                SCHEDULER,
                                request(
                                        AdmissionRequest.Verb.PATCH,
                                        task("{\"title\":\"t\",\"workspace\":\"ws1\"}"),
                                        old))
                        .allowed())
                .isTrue();
        assertThat(reviewAs(
                                SCHEDULER,
                                request(
                                        AdmissionRequest.Verb.PATCH,
                                        task("{\"title\":\"t\",\"workspace\":\"ws2\"}"),
                                        task("{\"title\":\"t\",\"workspace\":\"ws1\"}")))
                        .allowed())
                .isTrue();
    }

    @Test
    void runnerMayClearItsOwnBindingOnly() {
        ObjectNode bound = task("{\"title\":\"t\",\"workspace\":\"ws1\"}");
        // back to unstarted with the workspace cleared on failure
        assertThat(reviewAs(
                                RUNNER,
                                request(
                                        AdmissionRequest.Verb.PATCH,
                                        task("{\"title\":\"t\",\"status\":\"unstarted\"}"),
                                        bound))
                        .allowed())
                .isTrue();
        // a runner that holds no lease on ws1 cannot clear that binding
        assertThat(reviewAs(OTHER_RUNNER, request(AdmissionRequest.Verb.PATCH, task("{\"title\":\"t\"}"), bound))
                        .allowed())
                .isFalse();
    }

    @Test
    void runnerCannotBindOrMoveATask() {
        ObjectNode unbound = task("{\"title\":\"t\"}");
        assertThat(reviewAs(
                                RUNNER,
                                request(
                                        AdmissionRequest.Verb.PATCH,
                                        task("{\"title\":\"t\",\"workspace\":\"ws1\"}"),
                                        unbound))
                        .allowed())
                .isFalse();
        ObjectNode bound = task("{\"title\":\"t\",\"workspace\":\"ws1\"}");
        assertThat(reviewAs(
                                RUNNER,
                                request(
                                        AdmissionRequest.Verb.PATCH,
                                        task("{\"title\":\"t\",\"workspace\":\"ws2\"}"),
                                        bound))
                        .allowed())
                .isFalse();
    }

    @Test
    void plannerCannotBindButAdminCan() {
        ObjectNode old = task("{\"title\":\"t\"}");
        ObjectNode bound = task("{\"title\":\"t\",\"workspace\":\"ws1\"}");
        assertThat(reviewAs(PLANNER, request(AdmissionRequest.Verb.PATCH, bound, old))
                        .allowed())
                .isFalse();
        assertThat(reviewAs(ADMIN, request(AdmissionRequest.Verb.PATCH, bound, old))
                        .allowed())
                .isTrue();
    }

    @Test
    void writeWithoutPrincipalIsNotChecked() {
        ObjectNode old = task("{\"title\":\"t\"}");
        assertThat(hook.review(request(
                                AdmissionRequest.Verb.PATCH, task("{\"title\":\"t\",\"workspace\":\"ws1\"}"), old))
                        .allowed())
                .isTrue();
    }
}
