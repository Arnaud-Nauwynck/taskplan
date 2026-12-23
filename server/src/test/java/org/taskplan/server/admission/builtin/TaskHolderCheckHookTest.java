package org.taskplan.server.admission.builtin;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.taskplan.server.admission.AdmissionHook;
import org.taskplan.server.admission.AdmissionRequest;
import org.taskplan.server.admission.AdmissionResponse;
import org.taskplan.server.core.ErrorCode;
import org.taskplan.server.core.Resource;
import org.taskplan.server.core.ResourceStore;
import org.taskplan.server.security.Authorizer;
import org.taskplan.server.security.BuiltinRoles;
import org.taskplan.server.security.Principal;
import org.taskplan.server.security.Principal.PrincipalKind;
import org.taskplan.server.security.Principals;
import org.taskplan.server.store.memory.InMemoryResourceStore;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/** The {@code task-holder-check} built-in hook (PRD.md, built-in hook table): a claimed task belongs to its lease holder. */
class TaskHolderCheckHookTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final String PLAN = "proj";
    private static final String TASK_ID = "2026-12-22:7";
    private static final Principal ALICE = Principal.user("alice");
    private static final Principal BOB = Principal.user("bob");
    private static final Principal ADMIN = Principal.user(Authorizer.BREAK_GLASS_ADMIN);
    private static final Principal READY = Principal.system("ready");

    private final ResourceStore store = new InMemoryResourceStore(Clock.systemUTC());
    private final Authorizer authorizer = seededAuthorizer();
    private final AdmissionHook hook = new TaskHolderCheckHook(store, authorizer);

    private Authorizer seededAuthorizer() {
        BuiltinRoles.seed(store, Clock.systemUTC());
        return new Authorizer(store, Set.of(ADMIN));
    }

    /** Stores a lease on the task, held by {@code holder} until {@code expireTime}. */
    private void claim(String holder, Instant expireTime) {
        lease("task", holder, expireTime);
    }

    private void lease(String resourceType, String holder, Instant expireTime) {
        ObjectNode body = JSON.createObjectNode();
        body.put("resourceType", resourceType);
        body.put("holder", holder);
        body.put("ttl", "PT30M");
        Instant now = Instant.now();
        store.create(new Resource("lease", PLAN, TASK_ID, 0, now, now, holder, holder, Map.of(), expireTime, body));
    }

    private static ObjectNode json(String text) {
        return (ObjectNode) JSON.readTree(text);
    }

    private static AdmissionRequest patch(ObjectNode object, ObjectNode old) {
        return new AdmissionRequest("uid", AdmissionRequest.Verb.PATCH, "task", PLAN, TASK_ID, "x", object, old, false);
    }

    private static final ObjectNode OPEN = json("{\"title\":\"t\",\"status\":\"unstarted\"}");

    private AdmissionResponse review(Principal principal, AdmissionRequest request) {
        return Principals.runAs(principal, () -> hook.review(request));
    }

    private static ObjectNode withStatus(String status) {
        ObjectNode task = OPEN.deepCopy();
        task.put("status", status);
        return task;
    }

    private static ObjectNode withTitle(String title) {
        ObjectNode task = OPEN.deepCopy();
        task.put("title", title);
        return task;
    }

    private static Instant future() {
        return Instant.now().plus(Duration.ofMinutes(30));
    }

    @Test
    void isValidatingNamedAsTheBuiltin() {
        assertThat(hook.name()).isEqualTo("task-holder-check");
        assertThat(hook.phase()).isEqualTo(AdmissionHook.Phase.VALIDATING);
    }

    @Test
    void holderMayChangeStatus() {
        claim("user:alice", future());

        AdmissionResponse response = review(ALICE, patch(withStatus("in-progress"), OPEN));

        assertThat(response.allowed()).isTrue();
    }

    @Test
    void otherAgentIsRefusedWithHolderAndExpiry() {
        Instant expires = future();
        claim("user:alice", expires);

        AdmissionResponse response = review(BOB, patch(withStatus("in-progress"), OPEN));

        assertThat(response.allowed()).isFalse();
        assertThat(response.code()).isEqualTo(409);
        assertThat(response.error()).isEqualTo(ErrorCode.CLAIMED_BY_OTHER);
        assertThat(response.message()).contains("user:alice").contains(expires.toString());
    }

    @Test
    void otherAgentIsRefusedOnOutputsAndCloseReason() {
        claim("user:alice", future());
        ObjectNode closing = withStatus("unstarted");
        closing.put("closeReason", "completed");
        closing.put("outputSummary", "done");

        AdmissionResponse response = review(BOB, patch(closing, OPEN));

        assertThat(response.allowed()).isFalse();
    }

    @Test
    void adminBypassesTheClaim() {
        claim("user:alice", future());

        AdmissionResponse response = review(ADMIN, patch(withStatus("completed"), OPEN));

        assertThat(response.allowed()).isTrue();
    }

    @Test
    void unclaimedTaskIsWritableByAnyone() {
        AdmissionResponse response = review(BOB, patch(withStatus("in-progress"), OPEN));

        assertThat(response.allowed()).isTrue();
    }

    @Test
    void leaseOfAnotherResourceTypeIsNoClaim() {
        lease("workspace", "user:alice", future());

        AdmissionResponse response = review(BOB, patch(withStatus("in-progress"), OPEN));

        assertThat(response.allowed()).isTrue();
    }

    @Test
    void expiredClaimIsAbsentAndGuardsNothing() {
        claim("user:alice", Instant.now().minusSeconds(60));

        AdmissionResponse response = review(BOB, patch(withStatus("in-progress"), OPEN));

        assertThat(response.allowed()).isTrue();
    }

    @Test
    void changesToOtherFieldsAreNotRefusedOnAClaimedTask() {
        claim("user:alice", future());

        AdmissionResponse response = review(BOB, patch(withTitle("renamed"), OPEN));

        assertThat(response.allowed()).isTrue();
    }

    @Test
    void readyOperatorLabelPatchOnAClaimedTaskIsNotRefused() {
        // labels live outside the body and are not agent-owned: the check never looks at them
        claim("user:alice", future());

        AdmissionResponse response = review(READY, patch(OPEN.deepCopy(), OPEN));

        assertThat(response.allowed()).isTrue();
    }

    @Test
    void writeWithoutPrincipalIsAnInProcessCallAndNotChecked() {
        claim("user:alice", future());

        AdmissionResponse response = hook.review(patch(withStatus("in-progress"), OPEN));

        assertThat(response.allowed()).isTrue();
    }

    @Test
    void createIsNotChecked() {
        claim("user:alice", future());
        AdmissionRequest create = new AdmissionRequest(
                "uid", AdmissionRequest.Verb.CREATE, "task", PLAN, TASK_ID, "x", withStatus("completed"), null, false);

        AdmissionResponse response = review(BOB, create);

        assertThat(response.allowed()).isTrue();
    }

    @Test
    void theHolderIsCheckedByPrincipalNotByKind() {
        claim("service-account:agent", future());
        Principal agent = new Principal(PrincipalKind.SERVICE_ACCOUNT, "agent", Set.of());

        assertThat(review(agent, patch(withStatus("in-progress"), OPEN)).allowed())
                .isTrue();
        assertThat(review(ALICE, patch(withStatus("in-progress"), OPEN)).allowed())
                .isFalse();
    }
}
