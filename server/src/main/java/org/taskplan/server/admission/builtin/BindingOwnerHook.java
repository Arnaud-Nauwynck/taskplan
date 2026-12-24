package org.taskplan.server.admission.builtin;

import java.util.Objects;
import org.taskplan.server.admission.AdmissionHook;
import org.taskplan.server.admission.AdmissionRequest;
import org.taskplan.server.admission.AdmissionResponse;
import org.taskplan.server.core.PlanPath;
import org.taskplan.server.core.ResourceKey;
import org.taskplan.server.core.ResourceStore;
import org.taskplan.server.security.Authorizer;
import org.taskplan.server.security.Principal;
import org.taskplan.server.security.Principals;
import org.taskplan.server.security.Verb;
import tools.jackson.databind.JsonNode;

/**
 * Built-in hook {@code binding-owner} (PRD.md, built-in hook table and Actors and execution modes): only the scheduler binds
 * a task to a workspace, so setting or changing {@code task.workspace} needs the {@link Verb#BIND} verb on {@code task}.
 *
 * <p>A runner may release a binding it holds: clearing {@code workspace} (the failure path, back to {@code unstarted}) is also
 * allowed to the principal that holds the {@code lease} of type {@code workspace} named after the bound workspace, that is the
 * runner of that workspace. Such a runner may clear only its own binding; it cannot bind a task or move it to another
 * workspace. The lease is looked up in the plan of the
 * workspace, which is the plan of the task or an ancestor of it.
 *
 * <p>The change is detected on create, replace and patch: a write that leaves {@code workspace} as it was is never refused.
 * A write with no current principal is an in-process call made by the server itself and is not checked, as for
 * {@link PrivilegedFieldsHook}. Validating: it never changes the object.
 */
public final class BindingOwnerHook implements AdmissionHook {

    /** Name the resource naming this hook uses ({@code builtin: binding-owner}). */
    public static final String NAME = "binding-owner";

    /** Type this hook guards. */
    static final String TASK_TYPE = "task";

    /** Field holding the workspace a task is bound to. */
    static final String WORKSPACE_FIELD = "workspace";

    /** Type of the claims, including the workspace leases a runner holds. */
    static final String LEASE_TYPE = "lease";

    /** Type of the claims a workspace lease names. */
    static final String WORKSPACE_RESOURCE_TYPE = "workspace";

    private final ResourceStore store;
    private final Authorizer authorizer;

    /**
     * @param store reads the workspace lease of the runner that may clear a binding
     * @param authorizer decides whether the principal holds {@link Verb#BIND} on {@code task}
     */
    public BindingOwnerHook(ResourceStore store, Authorizer authorizer) {
        this.store = Objects.requireNonNull(store, "store");
        this.authorizer = Objects.requireNonNull(authorizer, "authorizer");
    }

    @Override
    public String name() {
        return NAME;
    }

    @Override
    public Phase phase() {
        return Phase.VALIDATING;
    }

    @Override
    public AdmissionResponse review(AdmissionRequest request) {
        if (!TASK_TYPE.equals(request.type()) || request.object() == null) {
            return AdmissionResponse.allow();
        }
        String before = workspaceOf(request.oldObject());
        String after = workspaceOf(request.object());
        if (Objects.equals(before, after)) {
            return AdmissionResponse.allow();
        }
        Principal principal = Principals.current().orElse(null);
        if (principal == null || authorizer.allows(principal, TASK_TYPE, Verb.BIND)) {
            return AdmissionResponse.allow();
        }
        if (after == null && before != null && holdsWorkspaceLease(principal, request.plan(), before)) {
            return AdmissionResponse.allow();
        }
        return AdmissionResponse.deny(
                403,
                "setting or clearing workspace on a task needs the bind verb on task"
                        + (after == null ? "; a runner may only clear the binding to its own workspace" : ""));
    }

    /** Whether {@code principal} holds the lease of {@code workspace}, so it is that workspace's runner. */
    private boolean holdsWorkspaceLease(Principal principal, String plan, String workspace) {
        return PlanPath.ancestorsOrSelf(plan).stream()
                .filter(candidate -> store.get(new ResourceKey(WORKSPACE_RESOURCE_TYPE, candidate, workspace))
                        .isPresent())
                .findFirst()
                .flatMap(owner -> store.get(new ResourceKey(LEASE_TYPE, owner, workspace)))
                .filter(lease ->
                        WORKSPACE_RESOURCE_TYPE.equals(textOf(lease.body().get("resourceType"))))
                .map(lease -> principal.id().equals(textOf(lease.body().get("holder"))))
                .orElse(false);
    }

    /** The workspace a task object is bound to, or null when unset (missing, null or blank). */
    private static String workspaceOf(JsonNode task) {
        if (task == null) {
            return null;
        }
        String value = textOf(task.get(WORKSPACE_FIELD));
        return value == null || value.isEmpty() ? null : value;
    }

    private static String textOf(JsonNode node) {
        return node == null || !node.isString() ? null : node.stringValue();
    }
}
