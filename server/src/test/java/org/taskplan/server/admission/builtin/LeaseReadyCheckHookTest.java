package org.taskplan.server.admission.builtin;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.taskplan.server.admission.AdmissionHook;
import org.taskplan.server.admission.AdmissionRequest;
import org.taskplan.server.admission.AdmissionResponse;
import org.taskplan.server.core.ErrorCode;
import org.taskplan.server.core.Resource;
import org.taskplan.server.core.ResourceKey;
import org.taskplan.server.core.ResourceStore;
import org.taskplan.server.security.Authorizer;
import org.taskplan.server.store.memory.InMemoryResourceStore;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/** The {@code lease-ready-check} built-in hook (decision taskplan-hde.13): a task claim is refused unless the task is ready. */
class LeaseReadyCheckHookTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final Instant NOW = Instant.parse("2026-12-22T10:00:00Z");
    private static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);
    private static final String PLAN = "proj";
    private static final String TASK_ID = "2026-12-22:7";

    private final ResourceStore store = new InMemoryResourceStore(CLOCK);
    private final LeaseReadyCheckHook hook = new LeaseReadyCheckHook(store, CLOCK, new Authorizer(store, Set.of()));

    /** Creates or overwrites a task of {@code plan} with the given status and optional blockers. */
    private void storeTaskIn(String plan, String id, String status, String... blockedBy) {
        ObjectNode body =
                JSON.createObjectNode().put("title", "t").put("spec", "s").put("status", status);
        var array = body.putArray("blockedBy");
        for (String blocker : blockedBy) {
            array.add(blocker);
        }
        put(new Resource("task", plan, id, 1, NOW, NOW, "u", "u", Map.of(), null, body));
    }

    private void storeTask(String id, String status, String... blockedBy) {
        storeTaskIn(PLAN, id, status, blockedBy);
    }

    private void put(Resource resource) {
        if (store.get(ResourceKey.of(resource)).isPresent()) {
            store.update(resource, null);
        } else {
            store.create(resource);
        }
    }

    /** Stores a lease of the task {@code taskId} that expires at {@code expire}. */
    private void storeLease(String taskId, Instant expire) {
        ObjectNode body = JSON.createObjectNode().put("resourceType", "task").put("holder", "user:bob");
        put(new Resource("lease", PLAN, taskId, 1, NOW, NOW, "u", "u", Map.of(), expire, body));
    }

    /** Stores an unstarted task whose {@code notBefore} is {@code notBefore}. */
    private void storeTaskWithNotBefore(String id, Instant notBefore) {
        ObjectNode body = JSON.createObjectNode()
                .put("title", "t")
                .put("spec", "s")
                .put("status", "unstarted")
                .put("notBefore", notBefore.toString());
        body.putArray("blockedBy");
        put(new Resource("task", PLAN, id, 1, NOW, NOW, "u", "u", Map.of(), null, body));
    }

    @Test
    void blockerOfAnAncestorPlanCounts() {
        storeTask("blocker", "started");
        storeTaskIn(PLAN + ".sub", TASK_ID, "unstarted", "blocker");
        assertThat(create(PLAN + ".sub", TASK_ID, claim("task")).allowed()).isFalse();
        storeTask("blocker", "completed");
        assertThat(create(PLAN + ".sub", TASK_ID, claim("task")).allowed()).isTrue();
    }

    @Test
    void isRunAgainAtCommit() {
        assertThat(hook.atCommit()).isTrue();
    }

    private static ObjectNode claim(String resourceType) {
        return JSON.createObjectNode().put("resourceType", resourceType);
    }

    private AdmissionResponse create(String id, ObjectNode object) {
        return create(PLAN, id, object);
    }

    private AdmissionResponse create(String plan, String id, ObjectNode object) {
        return hook.review(new AdmissionRequest(
                "uid", AdmissionRequest.Verb.CREATE, "lease", plan, id, "user:alice", object, null, false));
    }

    @Test
    void leaseInASubPlanOfTheTaskIsRefusedWithTheOwningPlan() {
        storeTask(TASK_ID, "unstarted");
        AdmissionResponse response = create(PLAN + ".sub", TASK_ID, claim("task"));
        assertThat(response.code()).isEqualTo(409);
        assertThat(response.error()).isEqualTo(ErrorCode.INHERITED_OBJECT);
        assertThat(response.owningPlan()).isEqualTo(PLAN);
    }

    @Test
    void leaseInAPlanThatDoesNotSeeTheTaskIsRefused() {
        storeTask(TASK_ID, "unstarted");
        AdmissionResponse response = create("other", TASK_ID, claim("task"));
        assertThat(response.error()).isEqualTo(ErrorCode.NOT_READY);
        assertThat(response.owningPlan()).isNull();
    }

    @Test
    void isValidatingAndNamedAfterItsBuiltin() {
        assertThat(hook.name()).isEqualTo("lease-ready-check");
        assertThat(hook.phase()).isEqualTo(AdmissionHook.Phase.VALIDATING);
    }

    @Test
    void readyTaskClaimIsAllowed() {
        storeTask(TASK_ID, "unstarted");
        assertThat(create(TASK_ID, claim("task")).allowed()).isTrue();
    }

    @Test
    void missingTaskIsRefusedWithNotReady() {
        AdmissionResponse response = create(TASK_ID, claim("task"));
        assertThat(response.allowed()).isFalse();
        assertThat(response.code()).isEqualTo(409);
        assertThat(response.error()).isEqualTo(ErrorCode.NOT_READY);
    }

    @Test
    void taskWithOpenBlockerIsRefused() {
        storeTask("blocker", "started");
        storeTask(TASK_ID, "unstarted", "blocker");
        AdmissionResponse response = create(TASK_ID, claim("task"));
        assertThat(response.allowed()).isFalse();
        assertThat(response.error()).isEqualTo(ErrorCode.NOT_READY);
    }

    @Test
    void taskWhoseBlockerReopenedIsRefusedThenAllowedOnceCompleted() {
        storeTask("blocker", "completed");
        storeTask(TASK_ID, "unstarted", "blocker");
        assertThat(create(TASK_ID, claim("task")).allowed()).isTrue();
        storeTask("blocker", "unstarted"); // the blocker reopened a moment ago
        assertThat(create(TASK_ID, claim("task")).allowed()).isFalse();
    }

    @Test
    void taskWithFutureNotBeforeIsRefusedWithNotReady() {
        storeTaskWithNotBefore(TASK_ID, NOW.plusSeconds(300));
        AdmissionResponse response = create(TASK_ID, claim("task"));
        assertThat(response.allowed()).isFalse();
        assertThat(response.code()).isEqualTo(409);
        assertThat(response.error()).isEqualTo(ErrorCode.NOT_READY);
    }

    @Test
    void taskWithPastNotBeforeIsAllowed() {
        storeTaskWithNotBefore(TASK_ID, NOW.minusSeconds(300));
        assertThat(create(TASK_ID, claim("task")).allowed()).isTrue();
    }

    @Test
    void completedOrClosedTaskIsRefused() {
        storeTask(TASK_ID, "completed");
        assertThat(create(TASK_ID, claim("task")).allowed()).isFalse();
    }

    @Test
    void liveLeaseOnTaskIsRefusedButExpiredLeaseIsNot() {
        storeTask(TASK_ID, "unstarted");
        storeLease(TASK_ID, NOW.plusSeconds(60));
        assertThat(create(TASK_ID, claim("task")).error()).isEqualTo(ErrorCode.ALREADY_EXISTS);
        storeLease(TASK_ID, NOW.minusSeconds(60));
        assertThat(create(TASK_ID, claim("task")).allowed()).isTrue();
    }

    @Test
    void workspaceLeaseNeedsAWorkspaceOfItsId() {
        storeTask(TASK_ID, "unstarted");
        AdmissionResponse response = create(TASK_ID, claim("workspace"));
        assertThat(response.allowed()).isFalse();
        assertThat(response.code()).isEqualTo(422);

        workspaceOfPool("ws-1", "pool-1", "push");
        assertThat(create("ws-1", claim("workspace")).allowed()).isTrue();
    }

    @Test
    void operatorLeaseNeedsAnOperatorName() {
        assertThat(create("operator.ready", claim("operator")).allowed()).isTrue();
        for (String id : new String[] {TASK_ID, "operator.", "ready"}) {
            AdmissionResponse response = create(id, claim("operator"));
            assertThat(response.allowed()).as(id).isFalse();
            assertThat(response.code()).isEqualTo(422);
        }
    }

    @Test
    void leaseWorkspaceMustBeTheOneTheTaskIsBoundTo() {
        storeTask(TASK_ID, "unstarted");
        bind(TASK_ID, "ws-1");

        assertThat(create(TASK_ID, claim("task").put("workspace", "ws-1")).allowed())
                .isTrue();
        AdmissionResponse other = create(TASK_ID, claim("task").put("workspace", "ws-2"));
        assertThat(other.allowed()).isFalse();
        assertThat(other.message()).contains("bound to workspace 'ws-1'");
        // a self-driven agent names no workspace
        assertThat(create(TASK_ID, claim("task")).allowed()).isTrue();
    }

    @Test
    void unboundTaskIsClaimedForAWorkspaceOfAPullPoolOnly() {
        storeTask(TASK_ID, "unstarted");
        workspaceOfPool("push-ws", "pushing", "push");
        workspaceOfPool("pull-ws", "pulling", "pull");

        assertThat(create(TASK_ID, claim("task").put("workspace", "pull-ws")).allowed())
                .isTrue();
        assertThat(create(TASK_ID, claim("task").put("workspace", "push-ws")).allowed())
                .isFalse();
    }

    private void bind(String taskId, String workspace) {
        Resource task = store.get(new ResourceKey("task", PLAN, taskId)).orElseThrow();
        ObjectNode body = task.body();
        body.put("workspace", workspace);
        store.update(new Resource("task", PLAN, taskId, 1, NOW, NOW, "u", "u", Map.of(), null, body), null);
    }

    private void workspaceOfPool(String workspace, String pool, String mode) {
        store.create(new Resource(
                "workspace-pool",
                PLAN,
                pool,
                1,
                NOW,
                NOW,
                "u",
                "u",
                Map.of(),
                null,
                JSON.createObjectNode().put("mode", mode)));
        store.create(new Resource(
                "workspace",
                PLAN,
                workspace,
                1,
                NOW,
                NOW,
                "u",
                "u",
                Map.of("pool", pool),
                null,
                JSON.createObjectNode()));
    }

    @Test
    void renewalsAndReleasesAreNotChecked() {
        ObjectNode object = claim("task");
        AdmissionRequest patch = new AdmissionRequest(
                "uid", AdmissionRequest.Verb.PATCH, "lease", PLAN, TASK_ID, "user:alice", object, object, false);
        assertThat(hook.review(patch).allowed()).isTrue();
    }
}
