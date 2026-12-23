package org.taskplan.server.api;

import static org.taskplan.server.api.RequestBodies.textOf;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.taskplan.server.core.ApiExceptions.InvalidException;
import org.taskplan.server.core.ErrorCode;
import org.taskplan.server.core.OwnerReference;
import org.taskplan.server.core.Plans;
import org.taskplan.server.core.Resource;
import org.taskplan.server.security.Authorizer;
import org.taskplan.server.security.Verb;
import tools.jackson.databind.node.ObjectNode;

/** Owner references and finalizers of a write (PRD.md, Garbage collection). */
final class OwnershipRules {

    private static final String WORKSPACE_TYPE = "workspace";
    private static final String TASKRUN_TYPE = "taskrun";
    private static final String ARTIFACT_TYPE = "artifact";

    private final Plans plans;
    private final Authorizer authorizer;

    OwnershipRules(Plans plans, Authorizer authorizer) {
        this.plans = plans;
        this.authorizer = authorizer;
    }

    /**
     * Owners must exist and be visible from {@code plan} (the same plan or an ancestor), and the ownership graph must stay
     * acyclic: no owner may reach the dependent {@code type}/{@code id} through its own owners. Dependent id is null on
     * create, when it cannot close a cycle.
     */
    void checkOwners(String plan, String type, String id, List<OwnerReference> owners) {
        Deque<Resource> pending = new ArrayDeque<>();
        for (OwnerReference owner : owners) {
            Resource found = plans.findVisible(owner.type(), plan, owner.id())
                    .orElseThrow(() -> new InvalidException(
                            ErrorCode.DANGLING_OWNER,
                            "owner " + owner.type() + " '" + owner.id() + "' does not exist in plan " + plan
                                    + " or its ancestors",
                            List.of()));
            pending.add(found);
        }
        Set<String> seen = new HashSet<>();
        while (!pending.isEmpty()) {
            Resource owner = pending.poll();
            if (id != null && owner.type().equals(type) && owner.id().equals(id)) {
                throw new InvalidException(
                        ErrorCode.OWNER_CYCLE,
                        "ownerReferences would make " + type + " '" + id + "' its own owner",
                        List.of());
            }
            if (!seen.add(owner.type() + "/" + owner.plan() + "/" + owner.id())) {
                continue;
            }
            for (OwnerReference up : owner.ownerReferences()) {
                plans.findVisible(up.type(), owner.plan(), up.id()).ifPresent(pending::add);
            }
        }
    }

    /**
     * The owner a built-in type gets on create and replace when the writer names none (built-in usage): a comment and a
     * taskrun are owned by their task, an artifact by its taskrun or else by its task, a lease by the task or workspace it
     * holds (the lease id is the id of that resource). Only an owner that exists is set, so a write that names none keeps
     * working as before.
     */
    List<OwnerReference> builtinOwners(String type, String plan, String id, ObjectNode body) {
        Optional<OwnerReference> owner = switch (type) {
            case TaskShow.COMMENT, TASKRUN_TYPE -> existingOwner(plan, TaskShow.TASK, textOf(body, "task"));
            case ARTIFACT_TYPE ->
                existingOwner(plan, TASKRUN_TYPE, textOf(body, "taskrun"))
                        .or(() -> existingOwner(plan, TaskShow.TASK, textOf(body, "task")));
            case TaskShow.LEASE -> {
                String held = textOf(body, "resourceType");
                yield TaskShow.TASK.equals(held) || WORKSPACE_TYPE.equals(held)
                        ? existingOwner(plan, held, id)
                        : Optional.empty();
            }
            default -> Optional.empty();
        };
        return owner.stream().toList();
    }

    private Optional<OwnerReference> existingOwner(String plan, String type, String id) {
        if (id == null || id.isBlank() || plans.findVisible(type, plan, id).isEmpty()) {
            return Optional.empty();
        }
        return Optional.of(new OwnerReference(type, id));
    }

    /**
     * Removing a finalizer needs the right to delete the object: an operator removes its own finalizer as the cleanup of a
     * delete it was asked to finish.
     */
    void checkFinalizerRemoval(String type, Resource current, List<String> next) {
        if (current != null && !next.containsAll(current.finalizers())) {
            authorizer.check(type, Verb.DELETE);
        }
    }

    /** A deleting object may only lose finalizers. */
    static void checkFinalizersAllowed(Resource current, List<String> finalizers) {
        if (current == null || !current.isDeleting()) {
            return;
        }
        for (String name : finalizers) {
            if (!current.finalizers().contains(name)) {
                throw new InvalidException(
                        ErrorCode.DELETION_IN_PROGRESS,
                        "finalizer '" + name + "' cannot be added to an object that is being deleted",
                        List.of());
            }
        }
    }
}
