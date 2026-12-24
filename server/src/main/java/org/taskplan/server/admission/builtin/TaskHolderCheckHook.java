package org.taskplan.server.admission.builtin;

import java.time.Instant;
import java.util.List;
import java.util.Objects;
import org.taskplan.server.admission.AdmissionHook;
import org.taskplan.server.admission.AdmissionRequest;
import org.taskplan.server.admission.AdmissionResponse;
import org.taskplan.server.core.ErrorCode;
import org.taskplan.server.core.ResourceKey;
import org.taskplan.server.core.ResourceStore;
import org.taskplan.server.security.Authorizer;
import org.taskplan.server.security.Principal;
import org.taskplan.server.security.Principals;
import org.taskplan.server.security.Verb;
import tools.jackson.databind.JsonNode;

/**
 * Built-in hook {@code task-holder-check} (PRD.md, built-in hook table and Built-in type: task): while a task is claimed, only
 * the holder of its {@code lease} (the lease of {@code resourceType: task} with the same id in the same plan) or an admin may
 * change the agent-owned fields of the task. A non-holder is refused with 409 {@code claimed_by_other}, naming the holder and the expiry of the claim.
 *
 * <p>The agent-owned fields are {@link #AGENT_OWNED_FIELDS}: the status, the close reason and the outputs a task ends with.
 * Writes that change none of them (comments, labels, title, spec, and so on) are never refused here, so an unclaimed task is
 * writable by anyone and label patches by the {@code system:ready} operator pass. Creates are not checked: a create takes a
 * free id, and an expired lease is absent from the store, so it guards nothing.
 *
 * <p>Only the principal decides holdership; the optional {@code agent} name of the lease is informational. A write with no
 * current principal is an in-process call made by the server itself and is not checked, as for {@link LeaseHolderCheckHook}.
 * Validating: it never changes the object.
 */
public final class TaskHolderCheckHook implements AdmissionHook {

    /** Name the resource naming this hook uses ({@code builtin: task-holder-check}). */
    public static final String NAME = "task-holder-check";

    /** Type this hook guards. */
    static final String TASK_TYPE = "task";

    /** Type of the claims that hold a task. */
    static final String LEASE_TYPE = "lease";

    /**
     * The fields a claimed task keeps for its holder: a status change, a close (which sets the close reason and the outputs)
     * and the outputs themselves. Other fields stay open to every writer.
     */
    static final List<String> AGENT_OWNED_FIELDS =
            List.of("status", "closeReason", "outputSummary", "outputFiles", "outputRefs");

    private final ResourceStore store;
    private final Authorizer authorizer;

    /**
     * @param store reads the lease of a task; an expired lease is absent and so guards nothing
     * @param authorizer decides whether the principal is an admin (holds {@code manage-security} everywhere)
     */
    public TaskHolderCheckHook(ResourceStore store, Authorizer authorizer) {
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

    /** A claim can be taken or lost while the write is on its way. */
    @Override
    public boolean atCommit() {
        return true;
    }

    @Override
    public AdmissionResponse review(AdmissionRequest request) {
        if (!TASK_TYPE.equals(request.type()) || request.object() == null || request.oldObject() == null) {
            // only a write to a stored task can change what a holder owns
            return AdmissionResponse.allow();
        }
        if (AGENT_OWNED_FIELDS.stream()
                .noneMatch(field -> !Objects.equals(
                        request.object().get(field), request.oldObject().get(field)))) {
            return AdmissionResponse.allow();
        }
        Principal principal = Principals.current().orElse(null);
        // The system principal is the server acting for itself (the garbage collector's cascade), not a user.
        if (principal == null || principal.kind() == Principal.PrincipalKind.SYSTEM) {
            return AdmissionResponse.allow();
        }
        // a lease of another resourceType may carry a task's id: it is no claim of the task
        var lease = store.get(new ResourceKey(LEASE_TYPE, request.plan(), request.id()))
                .filter(found -> TASK_TYPE.equals(textOf(found.body().get("resourceType"))));
        if (lease.isEmpty()) {
            return AdmissionResponse.allow();
        }
        String holder = textOf(lease.get().body().get("holder"));
        if (principal.id().equals(holder) || authorizer.allowsAllTypes(principal, Verb.MANAGE_SECURITY)) {
            return AdmissionResponse.allow();
        }
        Instant expireTime = lease.get().expireTime();
        return AdmissionResponse.deny(
                ErrorCode.CLAIMED_BY_OTHER,
                409,
                "task '" + request.id() + "' is claimed by " + holder + " until " + expireTime
                        + "; only its holder or an admin may change its status or outputs");
    }

    private static String textOf(JsonNode node) {
        return node == null || !node.isString() ? null : node.stringValue();
    }
}
