package org.taskplan.server.operators.gc;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.taskplan.server.core.ApiExceptions.NotFoundException;
import org.taskplan.server.core.ApiExceptions.VersionConflictException;
import org.taskplan.server.core.Event;
import org.taskplan.server.core.ListQuery;
import org.taskplan.server.core.OwnerReference;
import org.taskplan.server.core.PlanPath;
import org.taskplan.server.core.Plans;
import org.taskplan.server.core.Resource;
import org.taskplan.server.core.ResourceKey;
import org.taskplan.server.core.ResourceStore;
import org.taskplan.server.core.TypeCatalog;
import org.taskplan.server.operators.client.ApiClient;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * The built-in garbage collector (PRD.md, Garbage collection). It makes two passes over the stored objects, and every write
 * it makes is a normal API write by its own system principal, so it is audited and visible on the watch stream:
 *
 * <ol>
 *   <li>Orphans: an owner deleted with {@code propagation=orphan} carries {@link Resource#ORPHAN_FINALIZER}. Its dependents
 *       lose the owner from {@code ownerReferences}, then the finalizer is removed, which lets the owner go.
 *   <li>Background: a dependent with at least one owner reference, and none of its owners still present (an expired owner
 *       counts as absent), is deleted through the normal delete path, so its own finalizers and dependents apply.
 * </ol>
 *
 * <p>The work is idempotent: a pass that finds nothing to do writes nothing. A sweep runs after a delete or a deletion
 * mark is seen on the watch, and periodically, which also catches anything missed at start-up. A write that loses a race
 * (version conflict, object already gone) is skipped; the next sweep sees the latest state.
 */
public final class GarbageCollector implements AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger(GarbageCollector.class);
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final ResourceStore store;
    private final Plans plans;
    private final TypeCatalog types;
    private final ApiClient api;
    private final ScheduledExecutorService executor;
    private final AtomicBoolean sweepQueued = new AtomicBoolean();
    private ResourceStore.Subscription subscription; // guarded by this

    /**
     * @param api the client that performs the writes, running as the collector's own principal
     */
    public GarbageCollector(ResourceStore store, Plans plans, TypeCatalog types, ApiClient api) {
        this.store = store;
        this.plans = plans;
        this.types = types;
        this.api = api;
        this.executor = Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread thread = new Thread(runnable, "taskplan-garbage-collector");
            thread.setDaemon(true);
            return thread;
        });
    }

    /** Starts watching for deletes and a periodic sweep every {@code period}, first at once. Idempotent. */
    public synchronized void start(Duration period) {
        if (subscription != null) {
            return;
        }
        // a lost event may have been a delete
        subscription = store.watch(store.currentRevision(), this::onEvent, compacted -> requestSweep());
        long millis = Math.max(1, period.toMillis());
        executor.scheduleWithFixedDelay(this::requestSweep, 0, millis, TimeUnit.MILLISECONDS);
    }

    /** Runs on the writing thread: only queues a sweep. */
    private void onEvent(Event event) {
        Resource object = event.object();
        if (event.type() == Event.EventType.DELETED || (object != null && object.isDeleting())) {
            requestSweep();
        }
    }

    private void requestSweep() {
        if (sweepQueued.compareAndSet(false, true)) {
            try {
                executor.execute(this::sweepInBackground);
            } catch (RuntimeException closed) {
                sweepQueued.set(false); // shut down: nothing more to do
            }
        }
    }

    private void sweepInBackground() {
        sweepQueued.set(false);
        try {
            sweep();
        } catch (RuntimeException e) {
            LOG.warn("garbage collection sweep failed; retrying at the next trigger", e);
        }
    }

    /**
     * One pass over all stored objects.
     *
     * @return the number of writes made
     */
    public int sweep() {
        int writes = cascadeTerminatingPlans();
        writes += detachFromOrphanedOwners(allResources());
        for (Resource dependent : allResources()) {
            if (dependent.ownerReferences().isEmpty() || dependent.isDeleting() || hasLivingOwner(dependent)) {
                continue;
            }
            writes += deleteIfStillUnowned(dependent);
        }
        return writes;
    }

    /**
     * Plan pass: every plan of a subtree whose root is terminating (a cascading plan delete) is emptied and removed, deepest
     * plans first. Each resource goes through the normal delete path, so its finalizers and dependents apply; a resource
     * with finalizers stays until they are gone, and its plan waits with it. A plan is removed only when nothing is left
     * in its subtree.
     */
    private int cascadeTerminatingPlans() {
        List<Resource> allPlans = store.list(ListQuery.all(Plans.TYPE)).items();
        List<Resource> doomed = new ArrayList<>();
        for (Resource root : allPlans) {
            if (!root.isDeleting()) {
                continue;
            }
            for (Resource candidate : allPlans) {
                if (PlanPath.isAncestorOrSelf(root.id(), candidate.id()) && !doomed.contains(candidate)) {
                    doomed.add(candidate);
                }
            }
        }
        doomed.sort(Comparator.comparingInt((Resource p) -> p.id().split("\\.").length)
                .reversed());
        int writes = 0;
        for (Resource plan : doomed) {
            writes += deleteOwnContents(plan.id());
            if (!plans.hasContents(plan.id())) {
                writes += removePlan(plan);
            }
        }
        return writes;
    }

    /** Deletes the objects of every served type that belong to {@code plan} itself, through the normal delete path. */
    private int deleteOwnContents(String plan) {
        int writes = 0;
        for (String type : types.names()) {
            for (Resource object : store.list(new ListQuery(type, Set.of(plan), false, null, null, 0, null))
                    .items()) {
                if (object.isDeleting()) {
                    continue; // already waiting for its finalizers; a repeated delete writes nothing
                }
                try {
                    api.delete(ResourceKey.of(object), object.version());
                    writes++;
                } catch (RuntimeException e) {
                    reportFailure("delete", object, e);
                }
            }
        }
        return writes;
    }

    /**
     * Removes an emptied terminating plan. Plans are not part of the type catalog, so this is the store's own removal rather
     * than an API write; the version check still guards it against a concurrent change. A plan with finalizers stays until
     * they are removed.
     */
    private int removePlan(Resource plan) {
        if (!plan.finalizers().isEmpty()) {
            return plan.isDeleting() ? 0 : markTerminating(plan);
        }
        try {
            store.delete(ResourceKey.of(plan), plan.version());
            return 1;
        } catch (RuntimeException e) {
            reportFailure("remove plan", plan, e);
            return 0;
        }
    }

    /**
     * Sets the deletion time of a sub-plan with finalizers in a terminating subtree, so that their owners run their
     * cleanup and remove them.
     */
    private int markTerminating(Resource plan) {
        Instant now = Instant.now();
        Resource marked = new Resource(
                plan.type(),
                plan.plan(),
                plan.id(),
                plan.version(),
                plan.createdTime(),
                now,
                plan.createdBy(),
                plan.updatedBy(),
                plan.labels(),
                plan.expireTime(),
                plan.body(),
                plan.ownerReferences(),
                plan.finalizers(),
                now);
        try {
            store.update(marked, plan.version());
            return 1;
        } catch (RuntimeException e) {
            reportFailure("mark terminating the plan", plan, e);
            return 0;
        }
    }

    /** Orphan pass: detach each dependent from owners that carry the orphan finalizer, then drop that finalizer. */
    private int detachFromOrphanedOwners(List<Resource> all) {
        int writes = 0;
        for (Resource owner : all) {
            if (!owner.isDeleting() || !owner.finalizers().contains(Resource.ORPHAN_FINALIZER)) {
                continue;
            }
            OwnerReference ref = new OwnerReference(owner.type(), owner.id());
            boolean detached = true;
            for (Resource dependent : all) {
                if (!dependent.ownerReferences().contains(ref)
                        || !PlanPath.isAncestorOrSelf(owner.plan(), dependent.plan())) {
                    continue;
                }
                try {
                    Resource fresh = store.get(ResourceKey.of(dependent)).orElse(null);
                    if (fresh == null || !fresh.ownerReferences().contains(ref)) {
                        continue;
                    }
                    List<OwnerReference> remaining = new ArrayList<>(fresh.ownerReferences());
                    remaining.remove(ref);
                    ObjectNode patch = JSON.createObjectNode();
                    ArrayNode owners = patch.putArray("ownerReferences");
                    remaining.forEach(
                            o -> owners.addObject().put("type", o.type()).put("id", o.id()));
                    api.patch(ResourceKey.of(fresh), patch, fresh.version());
                    writes++;
                } catch (RuntimeException e) {
                    detached = false; // retried at the next sweep
                    reportFailure("detach", dependent, e);
                }
            }
            if (detached) {
                writes += removeOrphanFinalizer(owner);
            }
        }
        return writes;
    }

    private int removeOrphanFinalizer(Resource owner) {
        try {
            Resource fresh = store.get(ResourceKey.of(owner)).orElse(null);
            if (fresh == null || !fresh.finalizers().contains(Resource.ORPHAN_FINALIZER)) {
                return 0;
            }
            ObjectNode patch = JSON.createObjectNode();
            ArrayNode names = patch.putArray("finalizers");
            fresh.finalizers().stream()
                    .filter(n -> !n.equals(Resource.ORPHAN_FINALIZER))
                    .forEach(names::add);
            api.patch(ResourceKey.of(fresh), patch, fresh.version());
            return 1;
        } catch (RuntimeException e) {
            reportFailure("remove the orphan finalizer of", owner, e);
            return 0;
        }
    }

    private int deleteIfStillUnowned(Resource dependent) {
        try {
            Resource fresh = store.get(ResourceKey.of(dependent)).orElse(null);
            if (fresh == null || fresh.ownerReferences().isEmpty() || hasLivingOwner(fresh)) {
                return 0;
            }
            api.delete(ResourceKey.of(fresh), fresh.version());
            return 1;
        } catch (RuntimeException e) {
            reportFailure("collect", dependent, e);
            return 0;
        }
    }

    /**
     * A write that lost a race (version conflict, object already gone) is left for the next sweep, which sees the latest
     * state, so it is only logged at debug. Anything else, such as a denied write, is a fault and logs at warn.
     */
    private static void reportFailure(String action, Resource object, RuntimeException e) {
        if (e instanceof VersionConflictException || e instanceof NotFoundException) {
            LOG.debug("garbage collector could not {} {}: {}", action, object.id(), e.getMessage());
        } else {
            LOG.warn("garbage collector could not {} {}", action, object, e);
        }
    }

    /** True when an owner is still visible from the dependent's plan: the same plan or an ancestor, not expired. */
    private boolean hasLivingOwner(Resource dependent) {
        return dependent.ownerReferences().stream()
                .anyMatch(owner -> plans.findVisible(owner.type(), dependent.plan(), owner.id())
                        .isPresent());
    }

    private List<Resource> allResources() {
        List<Resource> all = new ArrayList<>();
        for (String type : types.names()) {
            all.addAll(store.list(ListQuery.all(type)).items());
        }
        return all;
    }

    /** Stops the watch and the sweeps. */
    @Override
    public synchronized void close() {
        if (subscription != null) {
            subscription.close();
            subscription = null;
        }
        executor.shutdownNow();
    }
}
