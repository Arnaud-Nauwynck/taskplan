package org.taskplan.server.admission.builtin;

import java.time.Clock;
import java.time.Instant;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.taskplan.server.core.AuditPage;
import org.taskplan.server.core.AuditQuery;
import org.taskplan.server.core.AuditRecord;
import org.taskplan.server.core.BuiltinDefinitions;
import org.taskplan.server.core.Resource;
import org.taskplan.server.core.ResourceKey;
import org.taskplan.server.core.ResourceStore;
import org.taskplan.server.core.TypeCatalog;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * Writes the {@code admission-hook} resources of the built-in hooks in the root plan, so admins see and can disable them
 * (PRD.md, Admission hooks). Each names its in-process implementation with {@code builtin}. Unedited hooks follow the
 * running release ({@link BuiltinDefinitions}). Deleting a built-in hook disables it for good: it is not created again; an
 * admin who wants it back creates it, as any other hook.
 */
public final class BuiltinAdmissionHooks {

    /** Type of the hook resources. */
    static final String ADMISSION_HOOK_TYPE = "admission-hook";

    /** Label marking resources the server ships, as for the built-in roles. */
    static final String BUILTIN_LABEL = "builtin";

    /** Resource id of the reference-visibility rule scoped to comments (the built-in is shared with task). */
    static final String COMMENT_REFERENCE_VISIBILITY = "comment-reference-visibility";

    private static final Logger LOG = LoggerFactory.getLogger(BuiltinAdmissionHooks.class);
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private BuiltinAdmissionHooks() {}

    /** Creates the built-in hooks that were never deleted, and upgrades the unedited older ones. */
    public static void seed(ResourceStore store, Clock clock) {
        Instant now = clock.instant();
        createIfMissing(store, CloseReasonHook.NAME, now, "task");
        createIfMissing(store, TaskOutputRequiredHook.NAME, now, "task");
        // tasks: a required review blocks completion, and only a planner or admin approves it
        createIfMissing(store, ReviewApprovalCheckHook.NAME, now, ReviewApprovalCheckHook.TASK_TYPE);
        createIfMissing(store, ReferenceVisibilityHook.NAME, now, "task");
        // tasks: blockedBy and parent may not close a cycle (decision taskplan-hde.6)
        createIfMissing(store, DagCycleCheckHook.NAME, now, "task");
        createIfMissing(store, PrivilegedFieldsHook.NAME, now, PrivilegedFieldsHook.TASK_TYPE);
        // tasks and comments: no shell syntax in context commands, byte limits, and no credentials in texts
        createIfMissing(store, TaskContentCheckHook.NAME, now, TaskContentCheckHook.TASK_TYPE);
        createIfMissing(
                store,
                "comment-content-check",
                TaskContentCheckHook.NAME,
                now,
                TaskContentCheckHook.COMMENT_TYPE,
                "validating",
                "create",
                "update",
                "patch");
        // tasks: only the bind verb (scheduler) sets or changes task.workspace; a runner may clear its own binding
        createIfMissing(store, BindingOwnerHook.NAME, now, BindingOwnerHook.TASK_TYPE);
        // workspaces: at most one read-write run in usage, never together with readers
        createIfMissing(store, WorkspaceUsageHook.NAME, now, WorkspaceUsageHook.WORKSPACE_TYPE);
        // a claimed task: only the holder of its lease (or an admin) changes its status and outputs
        createIfMissing(
                store,
                TaskHolderCheckHook.NAME,
                TaskHolderCheckHook.NAME,
                now,
                TaskHolderCheckHook.TASK_TYPE,
                "validating",
                "update",
                "patch");
        // tasks: a runner reports status and outputs only, an agent writes only the tasks it holds
        createIfMissing(
                store,
                TaskFieldLimitHook.NAME,
                TaskFieldLimitHook.NAME,
                now,
                TaskFieldLimitHook.TASK_TYPE,
                "validating",
                "update",
                "patch");
        // comments: the reference rule of the comment's task, the label that lists them, and the author rule
        createIfMissing(
                store,
                COMMENT_REFERENCE_VISIBILITY,
                ReferenceVisibilityHook.NAME,
                now,
                CommentTaskLabelHook.COMMENT_TYPE,
                "validating",
                "create",
                "update",
                "patch");
        createIfMissing(
                store,
                CommentTaskLabelHook.NAME,
                CommentTaskLabelHook.NAME,
                now,
                CommentTaskLabelHook.COMMENT_TYPE,
                "mutating",
                "create",
                "update",
                "patch");
        createIfMissing(
                store,
                CommentAuthorCheckHook.NAME,
                CommentAuthorCheckHook.NAME,
                now,
                CommentAuthorCheckHook.COMMENT_TYPE,
                "validating",
                "update",
                "patch",
                "delete");
        // artifacts: the server computes size and digest, and they never change
        createIfMissing(
                store,
                ArtifactContentHook.NAME,
                ArtifactContentHook.NAME,
                now,
                ArtifactContentHook.ARTIFACT_TYPE,
                "mutating",
                "create",
                "update",
                "patch");
        // views: the stored query parses and names only fields its target type can filter or sort on
        createIfMissing(store, ViewQueryHook.NAME, now, ViewQueryHook.VIEW_TYPE);
        // leases: the server stamps holder and expiry, then only the holder (or an admin) renews or releases them
        createIfMissing(
                store,
                LeaseStampHook.NAME,
                LeaseStampHook.NAME,
                now,
                LeaseStampHook.LEASE_TYPE,
                "mutating",
                "create",
                "update",
                "patch");
        createIfMissing(
                store,
                LeaseHolderCheckHook.NAME,
                LeaseHolderCheckHook.NAME,
                now,
                LeaseHolderCheckHook.LEASE_TYPE,
                "validating",
                "update",
                "patch",
                "delete");
        // a task claim is refused unless the task is ready in the DAG index (the claim re-checks readiness)
        createIfMissing(
                store,
                LeaseReadyCheckHook.NAME,
                LeaseReadyCheckHook.NAME,
                now,
                LeaseReadyCheckHook.LEASE_TYPE,
                "validating",
                "create");
    }

    /**
     * Creates the hook resource {@code id} running the built-in {@code builtin} for {@code type} when missing. The task hooks
     * are validating, run on create, replace and patch, and fail closed.
     */
    private static void createIfMissing(ResourceStore store, String name, Instant now, String type) {
        createIfMissing(store, name, name, now, type, "validating", "create", "update", "patch");
    }

    /** Creates the hook resource {@code id} for {@code type}, running the built-in {@code builtin}, when missing. */
    private static void createIfMissing(
            ResourceStore store, String id, String builtin, Instant now, String type, String mode, String... verbs) {
        if (store.get(new ResourceKey(ADMISSION_HOOK_TYPE, TypeCatalog.ROOT_PLAN, id))
                        .isEmpty()
                && wasDeleted(store, id)) {
            LOG.warn("built-in admission hook '{}' was deleted and is not restored; its rule is off", id);
            return;
        }
        ObjectNode body = JSON.createObjectNode();
        body.put("mode", mode);
        ObjectNode match = body.putObject("match");
        match.putArray("types").add(type);
        var verbArray = match.putArray("verbs");
        for (String verb : verbs) {
            verbArray.add(verb);
        }
        body.put("builtin", builtin);
        body.put("failurePolicy", "fail");
        BuiltinDefinitions.createOrUpgrade(
                store,
                new Resource(
                        ADMISSION_HOOK_TYPE,
                        TypeCatalog.ROOT_PLAN,
                        id,
                        0,
                        now,
                        now,
                        BuiltinDefinitions.SERVER,
                        BuiltinDefinitions.SERVER,
                        Map.of(BUILTIN_LABEL, "true"),
                        null,
                        body));
    }

    /** True when the audit log, which is never compacted, holds a delete of the hook {@code id}. */
    private static boolean wasDeleted(ResourceStore store, String id) {
        String next = null;
        do {
            AuditPage page =
                    store.audit(new AuditQuery(ADMISSION_HOOK_TYPE, TypeCatalog.ROOT_PLAN, id, null, null, 100, next));
            if (page.items().stream().anyMatch(record -> AuditRecord.DELETE.equals(record.verb()))) {
                return true;
            }
            next = page.continueToken();
        } while (next != null);
        return false;
    }
}
