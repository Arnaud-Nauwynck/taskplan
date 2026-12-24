package org.taskplan.server.core;

import java.util.Optional;
import java.util.Set;
import org.taskplan.server.core.ApiExceptions.AlreadyExistsException;
import org.taskplan.server.core.ApiExceptions.InheritedObjectException;
import org.taskplan.server.core.ApiExceptions.NotFoundException;
import org.taskplan.server.core.ApiExceptions.PlanTerminatingException;

/**
 * The plan rules the core enforces on every read and write (PRD.md, Built-in type: plan).
 *
 * <ul>
 *   <li>A plan is a resource of type {@code plan} stored in its own plan (id = plan path). It exists when that resource
 *       exists.
 *   <li>Reads see the object in the addressed plan or in one of its ancestors.
 *   <li>Writes address the owning plan; a write through a descendant path is rejected.
 *   <li>A type + id is unique across the whole plan tree (no shadowing).
 * </ul>
 */
public final class Plans {

    /** Resource type of plans. */
    public static final String TYPE = "plan";

    private final ResourceStore store;
    private final TypeCatalog types;

    /**
     * @param store the store holding plans and resources
     * @param types the registered resource types; {@code plan} itself is not one of them
     */
    public Plans(ResourceStore store, TypeCatalog types) {
        this.store = store;
        this.types = types;
    }

    /** The plan resource of {@code plan}, when it exists. */
    public Optional<Resource> find(String plan) {
        return store.get(new ResourceKey(TYPE, plan, plan));
    }

    /**
     * Requires plan {@code plan} to exist.
     *
     * @throws NotFoundException when it does not
     */
    public void requireExists(String plan) {
        if (find(plan).isEmpty()) {
            throw new NotFoundException("plan '" + plan + "' does not exist", null);
        }
    }

    /** The object of {@code type} and {@code id} visible from {@code plan}: its own or an ancestor's. */
    public Optional<Resource> findVisible(String type, String plan, String id) {
        for (String candidate : PlanPath.ancestorsOrSelf(plan)) {
            Optional<Resource> found = store.get(new ResourceKey(type, candidate, id));
            if (found.isPresent()) {
                return found;
            }
        }
        return Optional.empty();
    }

    /**
     * The object of {@code type} and {@code id} that a write through {@code plan} may change: plan {@code plan} must
     * exist, the object must be visible, and it must be owned by {@code plan} itself.
     *
     * @throws NotFoundException when the plan or the object is missing
     * @throws InheritedObjectException when the object belongs to an ancestor
     */
    public Resource findWritable(String type, String plan, String id) {
        requireExists(plan);
        Resource found = findVisible(type, plan, id)
                .orElseThrow(() -> new NotFoundException(
                        "resource not found: " + type + "/" + plan + "/" + id, type + "/" + plan + "/" + id));
        if (!found.plan().equals(plan)) {
            throw new InheritedObjectException(type + "/" + plan + "/" + id, found.plan());
        }
        return found;
    }

    /**
     * Requires that no other plan in the tree of {@code plan} holds {@code id} for {@code type}: neither an ancestor nor a
     * sub-plan of {@code plan}. Day ids are unique by construction, so callers skip this check for them.
     *
     * @throws AlreadyExistsException when another plan in the tree holds the id
     */
    public void requireUniqueInTree(String type, String plan, String id) {
        for (String ancestor : PlanPath.ancestorsOrSelf(plan)) {
            if (!ancestor.equals(plan)
                    && store.get(new ResourceKey(type, ancestor, id)).isPresent()) {
                throw new AlreadyExistsException(
                        "id '" + id + "' of type '" + type + "' is already used in ancestor plan '" + ancestor + "'",
                        type + "/" + plan + "/" + id);
            }
        }
        boolean inSubPlan =
                store.withId(type, id).stream().anyMatch(resource -> PlanPath.isAncestorOrSelf(plan, resource.plan()));
        if (inSubPlan) {
            throw new AlreadyExistsException(
                    "id '" + id + "' of type '" + type + "' is already used in a sub-plan of '" + plan + "'",
                    type + "/" + plan + "/" + id);
        }
    }

    /**
     * One page of {@code query} within {@code plan}: its own objects and, when {@code inherit} is set, its ancestors'.
     *
     * @throws NotFoundException when the plan does not exist
     */
    public ListResult list(ListQuery query, String plan, boolean inherit) {
        requireExists(plan);
        Set<String> scope = inherit ? Set.copyOf(PlanPath.ancestorsOrSelf(plan)) : Set.of(plan);
        return store.list(query.withPlans(scope));
    }

    /**
     * One page of {@code query} within {@code plan} and all its sub-plans (the plan's own objects and those of every
     * descendant). Used by operators that must see the whole plan tree.
     *
     * @throws NotFoundException when the plan does not exist
     */
    public ListResult listSubtree(ListQuery query, String plan) {
        requireExists(plan);
        return store.list(new ListQuery(
                query.type(),
                Set.of(plan),
                true,
                query.labelSelector(),
                query.fieldSelector(),
                query.sort(),
                query.limit(),
                query.continueToken(),
                query.textSearch()));
    }

    /**
     * One page of {@code query} in every plan of the server: the query's plan set must be empty. Used by operators that index
     * every top-level plan tree (each top-level plan is isolated, so a subtree list of {@code root} does not reach them).
     */
    public ListResult listEveryPlan(ListQuery query) {
        if (!query.plans().isEmpty()) {
            throw new IllegalArgumentException("listEveryPlan takes a query without plans");
        }
        return store.list(query);
    }

    /**
     * Requires that neither {@code plan} nor one of its ancestors is being deleted by a cascade (PRD.md, Garbage collection:
     * plan terminating). Creates in a terminating subtree are refused.
     *
     * @throws PlanTerminatingException when a plan of the chain has a deletion time
     */
    public void requireNotTerminating(String plan) {
        for (String candidate : PlanPath.ancestorsOrSelf(plan)) {
            if (find(candidate).map(Resource::isDeleting).orElse(false)) {
                throw new PlanTerminatingException(candidate, plan);
            }
        }
    }

    /**
     * True when the plan still has sub-plans or resources of any defined type. It reads only the store, so a commit guard
     * may call it.
     */
    public boolean hasContents(String plan) {
        for (Resource candidate : store.list(new ListQuery(TYPE, Set.of(plan), true, null, null, 0, null))
                .items()) {
            if (!candidate.id().equals(plan)) {
                return true;
            }
        }
        for (String type : types.storedNames()) {
            if (!store.list(new ListQuery(type, Set.of(plan), true, null, null, 0, null))
                    .items()
                    .isEmpty()) {
                return true;
            }
        }
        return false;
    }
}
