package org.taskplan.server.admission.builtin;

import java.time.Clock;
import java.time.Instant;
import java.util.Objects;
import java.util.Optional;
import org.taskplan.server.admission.AdmissionHook;
import org.taskplan.server.admission.AdmissionRequest;
import org.taskplan.server.admission.AdmissionResponse;
import org.taskplan.server.core.ErrorCode;
import org.taskplan.server.core.PlanPath;
import org.taskplan.server.core.Resource;
import org.taskplan.server.core.ResourceKey;
import org.taskplan.server.core.ResourceStore;
import org.taskplan.server.operators.ready.DagIndex;
import org.taskplan.server.operators.ready.DagIndex.TaskNode;
import org.taskplan.server.operators.ready.ReadyRules;
import org.taskplan.server.operators.reconcile.LeaderElection;
import org.taskplan.server.security.Authorizer;
import org.taskplan.server.security.Principal;
import org.taskplan.server.security.Principals;
import org.taskplan.server.security.Verb;
import tools.jackson.databind.JsonNode;

/**
 * Built-in hook {@code lease-ready-check} (PRD.md, Claim semantics; decision taskplan-hde.13): a claim of a task is refused
 * unless the task is ready at the time of the write. The lease of a task has the task's id, so the task is the one with the
 * lease's id. A task that is missing from the DAG index, or that the ready computation ({@link ReadyRules}) does not consider
 * ready, is refused with 409 {@code not_ready}. The client then takes the next candidate, which closes the window where the
 * ready label is eventually consistent and a blocker reopened a moment ago.
 *
 * <p>A lease that names a {@code workspace} must agree with the task's binding (PRD.md, Built-in type: lease): when
 * {@code task.workspace} is set it must be that workspace; when it is not set, the workspace may not belong to a
 * {@code push} pool, whose runners claim only tasks bound to them. A lease without a workspace (a self-driven agent) is not
 * concerned.
 *
 * <p>A task lease belongs in the plan of its task. One created in a sub-plan of that plan is refused with 409
 * {@code inherited_object}, naming the {@code owningPlan} to claim in; one created in any other plan, which does not see the
 * task, with 409 {@code not_ready}.
 *
 * <p>A lease is named after what it locks, so the other types are checked for their id: a {@code workspace} lease needs a
 * workspace of that id, visible from the plan, and an {@code operator} lease the id {@code operator.<name>}. Both are refused
 * with 422 otherwise, so that they cannot take the lease id of a task.
 *
 * <p>The leader lease of an operator is reserved: a create of an {@code operator} lease, or of any lease whose id starts
 * with {@code operator.}, needs the {@code lead-operator} verb on {@code lease} or {@code manage-security}, else 403. Whoever
 * holds such a lease stops that operator. The server's own operators (system principals and in-process calls) pass.
 *
 * <p>Only creates of leases are checked. Renewals and releases are not: the holder check and the lease id uniqueness guard
 * them. Validating: it never changes the object.
 */
public final class LeaseReadyCheckHook implements AdmissionHook {

    /** Name the resource naming this hook uses ({@code builtin: lease-ready-check}). */
    public static final String NAME = "lease-ready-check";

    /** Type this hook guards. */
    static final String LEASE_TYPE = "lease";

    /** The {@code resourceType} of the leases this hook checks: the claims of tasks. */
    static final String TASK_TYPE = "task";

    private static final String WORKSPACE_TYPE = "workspace";
    private static final String OPERATOR_TYPE = "operator";
    private static final String POOL_TYPE = "workspace-pool";
    private static final String POOL_LABEL = "pool";

    private final DagIndex index;
    private final ResourceStore store;
    private final Clock clock;
    private final Authorizer authorizer;

    /**
     * @param index the task graph and lease index, fed by the ready-label operator's informers
     * @param store reads the task when the index does not hold it yet: a task created a moment ago is not indexed at once
     * @param clock the server clock, used to tell expired leases and pending {@code notBefore} times apart
     * @param authorizer decides whether the current principal may take the leader lease of an operator
     */
    public LeaseReadyCheckHook(DagIndex index, ResourceStore store, Clock clock, Authorizer authorizer) {
        this.index = Objects.requireNonNull(index, "index");
        this.store = Objects.requireNonNull(store, "store");
        this.clock = Objects.requireNonNull(clock, "clock");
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
        if (!LEASE_TYPE.equals(request.type())
                || request.verb() != AdmissionRequest.Verb.CREATE
                || request.object() == null) {
            return AdmissionResponse.allow();
        }
        String resourceType = textOf(request.object().get("resourceType"));
        boolean operatorLease =
                OPERATOR_TYPE.equals(resourceType) || request.id().startsWith(LeaderElection.leaseId(""));
        if (operatorLease && !mayLeadOperators()) {
            return AdmissionResponse.deny(
                    403,
                    "an operator lease needs the " + Verb.LEAD_OPERATOR.wire() + " verb on " + LEASE_TYPE
                            + " or manage-security");
        }
        if (!TASK_TYPE.equals(resourceType)) {
            return checkHeldId(request.plan(), request.id(), resourceType);
        }
        String taskId = request.id();
        AdmissionResponse binding =
                checkWorkspace(request.plan(), taskId, textOf(request.object().get("workspace")));
        if (!binding.allowed()) {
            return binding;
        }
        Instant now = clock.instant();
        // The index is the graph the ready computation reads. A task it does not hold yet (its informer lags the store)
        // is
        // read from the store instead, with its direct blockers and its lease, so the answer is the same as the index
        // would give.
        // The index is keyed by id alone, so a node of another plan does not count.
        Optional<TaskNode> node =
                index.task(taskId).filter(found -> found.resource().plan().equals(request.plan()));
        DagIndex view = index;
        if (node.isEmpty()) {
            view = new DagIndex();
            Optional<Resource> task = store.get(new ResourceKey(TASK_TYPE, request.plan(), taskId));
            if (task.isEmpty()) {
                return visible(TASK_TYPE, request.plan(), taskId)
                        .map(inherited -> AdmissionResponse.denyInherited(
                                inherited.plan(),
                                "cannot claim task '" + taskId + "' in plan '" + request.plan()
                                        + "': it is owned by plan '" + inherited.plan() + "'; claim it there"))
                        .orElseGet(() -> notReady(taskId, "there is no such task in plan '" + request.plan() + "'"));
            }
            view.putTask(task.get());
            for (JsonNode blocker : task.get().body().path("blockedBy")) {
                if (blocker.isString()) {
                    visible(TASK_TYPE, request.plan(), blocker.stringValue()).ifPresent(view::putTask);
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

    /** Whether the current principal may create the leader lease of an operator. */
    private boolean mayLeadOperators() {
        Principal principal = Principals.current().orElse(null);
        return principal == null
                || principal.kind() == Principal.PrincipalKind.SYSTEM
                || authorizer.allows(principal, LEASE_TYPE, Verb.LEAD_OPERATOR)
                || authorizer.allowsAllTypes(principal, Verb.MANAGE_SECURITY);
    }

    /** The id of a lease that is not a task claim must name a resource of its own {@code resourceType}. */
    private AdmissionResponse checkHeldId(String plan, String id, String resourceType) {
        if (WORKSPACE_TYPE.equals(resourceType)
                && visible(WORKSPACE_TYPE, plan, id).isEmpty()) {
            return AdmissionResponse.deny(
                    422, "a workspace lease is named after its workspace: there is no workspace '" + id + "'");
        }
        String prefix = LeaderElection.leaseId("");
        if (OPERATOR_TYPE.equals(resourceType) && !(id.startsWith(prefix) && id.length() > prefix.length())) {
            return AdmissionResponse.deny(
                    422, "the id of an operator lease is '" + prefix + "<name>', not '" + id + "'");
        }
        return AdmissionResponse.allow();
    }

    private AdmissionResponse checkWorkspace(String plan, String taskId, String workspace) {
        if (workspace == null) {
            return AdmissionResponse.allow();
        }
        Optional<Resource> task = store.get(new ResourceKey(TASK_TYPE, plan, taskId));
        if (task.isEmpty()) {
            return AdmissionResponse.allow(); // the readiness check refuses a missing task
        }
        String bound = textOf(task.get().body().get("workspace"));
        if (bound != null) {
            return bound.equals(workspace)
                    ? AdmissionResponse.allow()
                    : notReady(taskId, "it is bound to workspace '" + bound + "', not '" + workspace + "'");
        }
        boolean push = visible(WORKSPACE_TYPE, plan, workspace)
                .map(found -> found.labels().get(POOL_LABEL))
                .flatMap(pool -> visible(POOL_TYPE, plan, pool))
                .map(pool -> !"pull".equals(textOf(pool.body().get("mode"))))
                .orElse(false);
        return push
                ? notReady(taskId, "it is not bound to workspace '" + workspace + "' of a push pool")
                : AdmissionResponse.allow();
    }

    private Optional<Resource> visible(String type, String plan, String id) {
        for (String candidate : PlanPath.ancestorsOrSelf(plan)) {
            Optional<Resource> found = store.get(new ResourceKey(type, candidate, id));
            if (found.isPresent()) {
                return found;
            }
        }
        return Optional.empty();
    }

    private static AdmissionResponse notReady(String taskId, String detail) {
        return AdmissionResponse.deny(ErrorCode.NOT_READY, 409, "cannot claim task '" + taskId + "': " + detail);
    }

    private static String textOf(JsonNode node) {
        return node == null || !node.isString() ? null : node.stringValue();
    }
}
