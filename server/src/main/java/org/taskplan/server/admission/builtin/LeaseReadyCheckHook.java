package org.taskplan.server.admission.builtin;

import java.time.Clock;
import java.time.Instant;
import java.util.Objects;
import java.util.Optional;
import org.taskplan.server.admission.AdmissionHook;
import org.taskplan.server.admission.AdmissionRequest;
import org.taskplan.server.admission.AdmissionResponse;
import org.taskplan.server.core.ErrorCode;
import org.taskplan.server.core.Resource;
import org.taskplan.server.core.ResourceKey;
import org.taskplan.server.core.ResourceStore;
import org.taskplan.server.operators.ready.DagIndex;
import org.taskplan.server.operators.ready.DagIndex.TaskNode;
import org.taskplan.server.operators.ready.ReadyRules;
import tools.jackson.databind.JsonNode;

/**
 * Built-in hook {@code lease-ready-check} (PRD.md, Claim semantics; decision taskplan-hde.13): a claim of a task is refused
 * unless the task is ready at the time of the write. The lease of a task has the task's id, so the task is the one with the
 * lease's id. A task that is missing from the DAG index, or that the ready computation ({@link ReadyRules}) does not consider
 * ready, is refused with 409 {@code not_ready}. The client then takes the next candidate, which closes the window where the
 * ready label is eventually consistent and a blocker reopened a moment ago.
 *
 * <p>Only creates of leases with {@code resourceType: task} are checked. Renewals and releases are not: the holder check and
 * the lease id uniqueness guard them. Validating: it never changes the object.
 */
public final class LeaseReadyCheckHook implements AdmissionHook {

    /** Name the resource naming this hook uses ({@code builtin: lease-ready-check}). */
    public static final String NAME = "lease-ready-check";

    /** Type this hook guards. */
    static final String LEASE_TYPE = "lease";

    /** The {@code resourceType} of the leases this hook checks: the claims of tasks. */
    static final String TASK_TYPE = "task";

    private final DagIndex index;
    private final ResourceStore store;
    private final Clock clock;

    /**
     * @param index the task graph and lease index, fed by the ready-label operator's informers
     * @param store reads the task when the index does not hold it yet: a task created a moment ago is not indexed at once
     * @param clock the server clock, used to tell expired leases and pending {@code notBefore} times apart
     */
    public LeaseReadyCheckHook(DagIndex index, ResourceStore store, Clock clock) {
        this.index = Objects.requireNonNull(index, "index");
        this.store = Objects.requireNonNull(store, "store");
        this.clock = Objects.requireNonNull(clock, "clock");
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
        if (!LEASE_TYPE.equals(request.type())
                || request.verb() != AdmissionRequest.Verb.CREATE
                || request.object() == null
                || !TASK_TYPE.equals(textOf(request.object().get("resourceType")))) {
            return AdmissionResponse.allow();
        }
        String taskId = request.id();
        Instant now = clock.instant();
        // The index is the graph the ready computation reads. A task it does not hold yet (its informer lags the store)
        // is
        // read from the store instead, with its direct blockers and its lease, so the answer is the same as the index
        // would give.
        Optional<TaskNode> node = index.task(taskId);
        DagIndex view = index;
        if (node.isEmpty()) {
            view = new DagIndex();
            Optional<Resource> task = store.get(new ResourceKey(TASK_TYPE, request.plan(), taskId));
            if (task.isEmpty()) {
                return notReady(taskId, "task '" + taskId + "' does not exist");
            }
            view.putTask(task.get());
            for (JsonNode blocker : task.get().body().path("blockedBy")) {
                if (blocker.isString()) {
                    store.get(new ResourceKey(TASK_TYPE, request.plan(), blocker.stringValue()))
                            .ifPresent(view::putTask);
                }
            }
            store.get(new ResourceKey(LEASE_TYPE, request.plan(), taskId)).ifPresent(view::putLease);
            node = view.task(taskId);
        }
        ReadyRules.Decision decision = ReadyRules.evaluate(node.get(), view, now);
        if (!decision.ready()) {
            return notReady(
                    taskId,
                    "task '" + taskId + "' is not ready: its status is '"
                            + node.get().status()
                            + "', or it has a live claim, an unsatisfied blocker, or a notBefore in the future");
        }
        return AdmissionResponse.allow();
    }

    private static AdmissionResponse notReady(String taskId, String detail) {
        return AdmissionResponse.deny(ErrorCode.NOT_READY, 409, "cannot claim task '" + taskId + "': " + detail);
    }

    private static String textOf(JsonNode node) {
        return node == null || !node.isString() ? null : node.stringValue();
    }
}
