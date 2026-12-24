package org.taskplan.server.operators.scheduler;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.taskplan.server.core.ApiException;
import org.taskplan.server.core.ApiExceptions.VersionConflictException;
import org.taskplan.server.core.ListResult;
import org.taskplan.server.core.PlanPath;
import org.taskplan.server.core.Resource;
import org.taskplan.server.core.ResourceKey;
import org.taskplan.server.operators.client.ApiClient;
import org.taskplan.server.operators.client.ApiClient.ListOptions;
import org.taskplan.server.operators.ready.DagIndex;
import org.taskplan.server.operators.reconcile.LeaderElection;
import org.taskplan.server.operators.scheduler.SchedulerRules.Context;
import org.taskplan.server.operators.scheduler.SchedulerRules.Reason;
import org.taskplan.server.operators.scheduler.SchedulerRules.TaskView;
import org.taskplan.server.operators.scheduler.SchedulerRules.WorkspaceView;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * The built-in scheduler operator (PRD.md, Scheduling cycle; Actors and execution modes). Each cycle reads a snapshot of
 * workspaces, workspace pools, tasks and taskruns, then binds every ready push task that has a {@code shellCommand} and a
 * {@code workspaceSelector} to the best workspace that passes the filters, by a merge-patch of {@code workspace} with the task's {@code version}.
 *
 * <p>Each cycle first releases the bindings no runner will ever start: a task with a {@code workspaceSelector} that is not
 * started and has no {@code shellCommand} (bound before that rule, or its command cleared since) gets its {@code workspace}
 * cleared, with its {@code version}, so that the workspace is offered again. A started task keeps its binding.
 *
 * <p>The snapshot covers every plan of the server. A task is only bound to a workspace of its own plan or of an ancestor.
 *
 * <ul>
 *   <li>Order: priority, then age, then id.
 *   <li>A workspace bound by an open task, or in use, is not offered again, so one idle workspace is never bound twice,
 *       even by a cycle that runs before the runner has taken its lease.
 *   <li>A workspace being deleted (it has a {@code deletionTime}, and stays until its finalizers are removed) is never
 *       offered.
 *   <li>A conflict on the bind (another writer changed the task) skips the task until the next cycle.
 *   <li>No candidate: the task gets {@code labels.scheduling=pending} and {@code labels.schedulingReason}.
 *   <li>A ready, unbound, waiting task with a {@code workspaceSelector} and no {@code shellCommand} is not placed: it gets
 *       the same labels with the reason {@code no-shell-command}, and a warning is logged when they are set.
 *   <li>Attempts: a task with {@code maxAttempts} failed taskruns gets {@code labels.schedule=exhausted} and is not bound
 *       again; a failed run delays the next bind by the backoff in {@link SchedulerRules#notBefore}. The failures counted
 *       at that moment are kept in {@code labels.scheduleForgivenFailures}: once the {@code schedule} label is cleared,
 *       only later failures count.
 * </ul>
 *
 * <p>Runs as the {@code system:scheduler} principal, and leads through the lease {@code operator.scheduler} when an election
 * is given, so one replica runs the cycle. Cycles are periodic rather than event driven: a change in the cluster is seen at
 * the next cycle.
 */
public final class SchedulerOperator implements AutoCloseable {

    /** The operator name: its leader lease is {@code operator.scheduler}. */
    public static final String NAME = "scheduler";

    private static final Logger LOG = LoggerFactory.getLogger(SchedulerOperator.class);
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final int PAGE_SIZE = 500;
    private static final String WORKSPACE_POOL_TYPE = "workspace-pool";
    private static final String WORKSPACE_TYPE = "workspace";
    private static final String TASK_TYPE = DagIndex.TASK_TYPE;
    private static final String TASKRUN_TYPE = "taskrun";
    private static final String READY_LABEL = "ready";
    private static final String MODE_PUSH = "push";

    private final ApiClient api;
    private final Clock clock;
    private final LeaderElection election;
    private final Duration period;
    private final ScheduledExecutorService executor;

    /**
     * @param api the client, running as {@code system:scheduler}
     * @param clock the time source for backoff
     * @param election the leader election, or {@code null} for a single replica that always leads
     * @param period the delay between two cycles
     */
    public SchedulerOperator(ApiClient api, Clock clock, LeaderElection election, Duration period) {
        this.api = api;
        this.clock = clock;
        this.election = election;
        this.period = period;
        this.executor = Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread thread = new Thread(runnable, "taskplan-scheduler");
            thread.setDaemon(true);
            return thread;
        });
    }

    /** Starts the periodic cycle. */
    public void start() {
        long millis = period.toMillis();
        executor.scheduleWithFixedDelay(this::tickSafely, millis, millis, TimeUnit.MILLISECONDS);
    }

    @Override
    public void close() {
        executor.shutdownNow();
    }

    /** One leader step, then a cycle when this replica leads; errors are logged and the next tick runs. */
    void tickSafely() {
        try {
            if (election == null || election.tick()) {
                runCycle();
            }
        } catch (RuntimeException e) {
            LOG.warn("scheduling cycle failed", e);
        }
    }

    /**
     * One scheduling cycle over a fresh snapshot.
     *
     * @return the number of tasks bound in this cycle
     */
    public int runCycle() {
        Instant now = clock.instant();
        Map<String, Map<String, String>> pools = poolModes();
        List<Resource> workspaces = listAll(WORKSPACE_TYPE);
        List<Resource> tasks = listAll(TASK_TYPE);
        Map<Ref, Resource> tasksById = new HashMap<>();
        tasks.forEach(task -> tasksById.put(Ref.of(task, task.id()), task));
        Map<Ref, Attempts> attempts = failedAttempts(listAll(TASKRUN_TYPE));

        Map<Ref, Placement> views = new HashMap<>();
        workspaces.forEach(
                ws -> views.put(Ref.of(ws, ws.id()), new Placement(ws.plan(), ws.isDeleting(), WorkspaceView.of(ws))));

        Set<Ref> released = releaseUnrunnableBindings(tasks);
        // a workspace is taken by every open task bound to it, and by a read-write run
        Set<Ref> taken = new HashSet<>();
        for (Resource task : tasks) {
            String bound = SchedulerRules.text(task.body().path("workspace"));
            if (bound != null
                    && !released.contains(Ref.of(task, task.id()))
                    && SchedulerRules.isOpen(SchedulerRules.text(task.body().path("status")))) {
                taken.add(Ref.resolve(task, bound, views));
            }
        }
        views.forEach((ref, placement) -> {
            if (placement.view().readWriteBusy() || placement.view().readOnlyBusy()) {
                taken.add(ref);
            }
        });
        // the load of a host counts the workspaces of every plan tree
        Map<String, Integer> busyPerHost = new HashMap<>();
        for (Ref ref : taken) {
            Placement placement = views.get(ref);
            if (placement != null && placement.view().host() != null) {
                busyPerHost.merge(placement.view().host(), 1, Integer::sum);
            }
        }

        tasks.stream().filter(this::lacksCommand).forEach(this::markNoShellCommand);

        List<Resource> ready = tasks.stream()
                .filter(this::isCandidate)
                .sorted(Comparator.<Resource>comparingInt(SchedulerRules::priority)
                        .thenComparing(Resource::createdTime, Comparator.nullsLast(Comparator.naturalOrder()))
                        .thenComparing(Resource::id))
                .toList();

        int bound = 0;
        for (Resource task : ready) {
            Attempts used = attempts.getOrDefault(Ref.of(task, task.id()), Attempts.NONE);
            int maxAttempts = maxAttempts(task);
            // failures recorded when the task was last exhausted no longer count once the label is cleared
            int counted = Math.max(0, used.count() - forgivenFailures(task));
            if (SchedulerRules.exhausted(counted, maxAttempts)) {
                // exhausted tasks are no candidates any more: runs once per exhaustion, labels it, then comments
                Map<String, String> labels = Map.of(
                        SchedulerRules.SCHEDULE_LABEL,
                        SchedulerRules.EXHAUSTED,
                        SchedulerRules.FORGIVEN_LABEL,
                        Integer.toString(used.count()));
                if (setLabels(task, labels)) {
                    commentExhausted(task, counted);
                }
                clearNoShellCommandReason(task);
                continue;
            }
            if (now.isBefore(SchedulerRules.notBefore(counted, used.lastEnd()))) {
                clearNoShellCommandReason(task);
                continue;
            }

            TaskView view = TaskView.of(task, parentOf(task, tasksById));
            List<WorkspaceView> free = new ArrayList<>();
            // a taken workspace is shown as busy, so the pending reason counts it as "no idle workspace"
            List<WorkspaceView> all = new ArrayList<>();
            // only the workspaces of the task's plan or of an ancestor are visible to it
            views.forEach((ref, placement) -> {
                if (placement.deleting() || !PlanPath.isAncestorOrSelf(placement.plan(), task.plan())) {
                    return;
                }
                if (taken.contains(ref)) {
                    all.add(placement.view().withPhase("busy"));
                } else {
                    all.add(placement.view());
                    free.add(placement.view());
                }
            });
            Context context = new Context(visiblePools(pools, task.plan()), busyPerHost);
            List<WorkspaceView> ranked = SchedulerRules.rank(
                    view, free, context, SchedulerRules.DEFAULT_FILTERS, SchedulerRules.DEFAULT_SCORERS);
            if (ranked.isEmpty()) {
                Reason reason = SchedulerRules.pendingReason(view, all, context, SchedulerRules.DEFAULT_FILTERS);
                setLabels(
                        task,
                        Map.of(SchedulerRules.PENDING_LABEL, "pending", SchedulerRules.REASON_LABEL, reason.wire()));
                continue;
            }
            WorkspaceView chosen = ranked.get(0);
            if (bind(task, chosen.id())) {
                taken.add(Ref.resolve(task, chosen.id(), views));
                if (chosen.host() != null) {
                    busyPerHost.merge(chosen.host(), 1, Integer::sum);
                }
                bound++;
            }
        }
        return bound;
    }

    /** A ready runner task that waits for a workspace but has nothing for a runner to execute. */
    private boolean lacksCommand(Resource task) {
        return "true".equals(task.labels().get(READY_LABEL))
                && SchedulerRules.isWaiting(SchedulerRules.text(task.body().path("status")))
                && SchedulerRules.text(task.body().path("workspace")) == null
                && !SchedulerRules.EXHAUSTED.equals(task.labels().get(SchedulerRules.SCHEDULE_LABEL))
                && isRunnerTask(task)
                && !SchedulerRules.hasShellCommand(task);
    }

    /** Labels the task pending for want of a command; patches and warns only when the labels change. */
    private void markNoShellCommand(Resource task) {
        String reason = Reason.NO_SHELL_COMMAND.wire();
        if (reason.equals(task.labels().get(SchedulerRules.REASON_LABEL))
                && "pending".equals(task.labels().get(SchedulerRules.PENDING_LABEL))) {
            return;
        }
        if (setLabels(task, Map.of(SchedulerRules.PENDING_LABEL, "pending", SchedulerRules.REASON_LABEL, reason))) {
            LOG.warn("task {} of plan {} has no shellCommand: it is not scheduled", task.id(), task.plan());
        }
    }

    /**
     * Removes the {@code no-shell-command} labels of a task that has got its command since, when this cycle does not look
     * for a workspace for it (backoff, exhausted) and so would not replace the reason.
     */
    private void clearNoShellCommandReason(Resource task) {
        if (!Reason.NO_SHELL_COMMAND.wire().equals(task.labels().get(SchedulerRules.REASON_LABEL))) {
            return;
        }
        ObjectNode patch = JSON.createObjectNode();
        patch.set("labels", clearedSchedulingLabels(task));
        try {
            api.patch(ResourceKey.of(task), patch, null);
        } catch (ApiException e) {
            LOG.warn("clearing scheduling labels on task {} failed: {}", task.id(), e.getMessage());
        }
    }

    /** A task the scheduler may place: ready, open, with a command and a selector, unbound, not exhausted. */
    private boolean isCandidate(Resource task) {
        if (!"true".equals(task.labels().get(READY_LABEL))) {
            return false;
        }
        if (!SchedulerRules.isOpen(SchedulerRules.text(task.body().path("status")))) {
            return false;
        }
        if (SchedulerRules.text(task.body().path("workspace")) != null) {
            return false;
        }
        if (SchedulerRules.EXHAUSTED.equals(task.labels().get(SchedulerRules.SCHEDULE_LABEL))) {
            return false;
        }
        // without a command a runner leaves the task bound for ever, and it holds the workspace
        if (!SchedulerRules.hasShellCommand(task)) {
            return false;
        }
        return isRunnerTask(task);
    }

    /** A task with a non-empty {@code workspaceSelector}: one this operator binds. */
    private static boolean isRunnerTask(Resource task) {
        return task.body().path("workspaceSelector").isObject()
                && !task.body().path("workspaceSelector").isEmpty();
    }

    /**
     * Clears {@code workspace} on the bound runner tasks that wait to start and have no command: a runner leaves them alone,
     * so they would hold their workspace for ever. A binding of a task without a selector is not this operator's and stays.
     *
     * @return the tasks released
     */
    private Set<Ref> releaseUnrunnableBindings(List<Resource> tasks) {
        Set<Ref> released = new HashSet<>();
        for (Resource task : tasks) {
            String workspace = SchedulerRules.text(task.body().path("workspace"));
            if (workspace == null
                    || !SchedulerRules.isWaiting(SchedulerRules.text(task.body().path("status")))
                    || !isRunnerTask(task)
                    || SchedulerRules.hasShellCommand(task)) {
                continue;
            }
            ObjectNode patch = JSON.createObjectNode();
            patch.putNull("workspace");
            try {
                api.patch(ResourceKey.of(task), patch, task.version());
                released.add(Ref.of(task, task.id()));
                LOG.info("task {} has no shellCommand: released workspace {}", task.id(), workspace);
            } catch (VersionConflictException conflict) {
                LOG.debug("task {} changed during the scheduling cycle; retrying next cycle", task.id());
            } catch (ApiException e) {
                LOG.warn("releasing workspace {} from task {} failed: {}", workspace, task.id(), e.getMessage());
            }
        }
        return released;
    }

    /**
     * Merge-patches {@code workspace} with the task's version. A conflict means the task changed since the snapshot: it is
     * skipped until the next cycle.
     */
    private boolean bind(Resource task, String workspaceId) {
        ObjectNode patch = JSON.createObjectNode();
        patch.put("workspace", workspaceId);
        patch.set("labels", clearedSchedulingLabels(task));
        try {
            api.patch(ResourceKey.of(task), patch, task.version());
            return true;
        } catch (VersionConflictException conflict) {
            LOG.debug("task {} changed during the scheduling cycle; retrying next cycle", task.id());
            return false;
        } catch (ApiException e) {
            LOG.warn("binding task {} to workspace {} failed: {}", task.id(), workspaceId, e.getMessage());
            return false;
        }
    }

    private ObjectNode clearedSchedulingLabels(Resource task) {
        ObjectNode labels = JSON.createObjectNode();
        if (task.labels().containsKey(SchedulerRules.PENDING_LABEL)) {
            labels.putNull(SchedulerRules.PENDING_LABEL);
        }
        if (task.labels().containsKey(SchedulerRules.REASON_LABEL)) {
            labels.putNull(SchedulerRules.REASON_LABEL);
        }
        return labels;
    }

    /**
     * Merge-patches the given labels, only when one of them differs from the task.
     *
     * @return false when the patch failed; true when it was applied or nothing had to change
     */
    private boolean setLabels(Resource task, Map<String, String> wanted) {
        ObjectNode labels = JSON.createObjectNode();
        for (Map.Entry<String, String> entry : wanted.entrySet()) {
            if (!entry.getValue().equals(task.labels().get(entry.getKey()))) {
                labels.put(entry.getKey(), entry.getValue());
            }
        }
        if (labels.isEmpty()) {
            return true;
        }
        ObjectNode patch = JSON.createObjectNode();
        patch.set("labels", labels);
        try {
            api.patch(ResourceKey.of(task), patch, null);
            return true;
        } catch (ApiException e) {
            LOG.warn("setting scheduling labels on task {} failed: {}", task.id(), e.getMessage());
            return false;
        }
    }

    /** Posts a comment on the task that has used up its attempts, so that a human looks at it. */
    private void commentExhausted(Resource task, int failedAttempts) {
        ObjectNode comment = JSON.createObjectNode();
        comment.put("task", task.id());
        comment.put("kind", "comment");
        comment.put(
                "body",
                "scheduler: " + failedAttempts + " failed attempt(s) reached maxAttempts="
                        + maxAttempts(task) + "; the task is not scheduled again (label schedule="
                        + SchedulerRules.EXHAUSTED + "). Clear the label to retry it.");
        try {
            api.create(task.plan(), "comment", comment);
        } catch (ApiException e) {
            LOG.warn("commenting exhausted task {} failed: {}", task.id(), e.getMessage());
        }
    }

    /** The mode of each pool, per top-level plan tree. */
    private Map<String, Map<String, String>> poolModes() {
        Map<String, Map<String, String>> modes = new HashMap<>();
        for (Resource pool : listAll(WORKSPACE_POOL_TYPE)) {
            String mode = SchedulerRules.text(pool.body().path("mode"));
            modes.computeIfAbsent(Ref.tree(pool.plan()), tree -> new HashMap<>())
                    .put(pool.id(), mode == null ? MODE_PUSH : mode);
        }
        return modes;
    }

    /** The pool modes a task of {@code plan} sees: those of its tree and of the root plan. */
    private static Map<String, String> visiblePools(Map<String, Map<String, String>> pools, String plan) {
        Map<String, String> modes = new HashMap<>(pools.getOrDefault(PlanPath.ROOT, Map.of()));
        modes.putAll(pools.getOrDefault(Ref.tree(plan), Map.of()));
        return modes;
    }

    private static Resource parentOf(Resource task, Map<Ref, Resource> tasksById) {
        String parent = SchedulerRules.text(task.body().path("parent"));
        return parent == null ? null : tasksById.get(Ref.resolve(task, parent, tasksById));
    }

    private static int maxAttempts(Resource task) {
        var node = task.body().path("maxAttempts");
        return node.isInt() ? node.asInt() : SchedulerRules.DEFAULT_MAX_ATTEMPTS;
    }

    /** The failures that no longer count, from {@link SchedulerRules#FORGIVEN_LABEL}; 0 when absent or not a number. */
    private static int forgivenFailures(Resource task) {
        String value = task.labels().get(SchedulerRules.FORGIVEN_LABEL);
        try {
            return value == null ? 0 : Math.max(0, Integer.parseInt(value));
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    /** Failed taskruns per task, with the latest end time of a failed run. */
    private static Map<Ref, Attempts> failedAttempts(List<Resource> taskruns) {
        Map<Ref, Attempts> out = new HashMap<>();
        for (Resource run : taskruns) {
            if (!"failed".equals(SchedulerRules.text(run.body().path("phase")))) {
                continue;
            }
            String task = SchedulerRules.text(run.body().path("task"));
            if (task == null) {
                continue;
            }
            Instant end = parseInstant(SchedulerRules.text(run.body().path("endTime")));
            out.merge(
                    Ref.of(run, task),
                    new Attempts(1, end),
                    (a, b) -> new Attempts(a.count() + b.count(), latest(a.lastEnd(), b.lastEnd())));
        }
        return out;
    }

    private static Instant latest(Instant a, Instant b) {
        if (a == null) {
            return b;
        }
        if (b == null) {
            return a;
        }
        return a.isAfter(b) ? a : b;
    }

    private static Instant parseInstant(String text) {
        try {
            return text == null ? null : Instant.parse(text);
        } catch (RuntimeException e) {
            return null;
        }
    }

    private List<Resource> listAll(String type) {
        List<Resource> out = new ArrayList<>();
        ListOptions first = ListOptions.everyPlan(type, PAGE_SIZE, null);
        String token = null;
        do {
            ListResult page = api.list(token == null ? first : first.withContinue(token));
            out.addAll(page.items());
            token = page.continueToken();
        } while (token != null);
        return out;
    }

    /**
     * A resource of one type, by top-level plan tree and id: ids are unique within a tree but repeat across trees, and a
     * reference never leaves its tree, except to the root plan (a tree of its own here).
     */
    private record Ref(String tree, String id) {
        /** The resource {@code id} in the tree of {@code from}. */
        static Ref of(Resource from, String id) {
            return new Ref(tree(from.plan()), id);
        }

        /** The resource {@code id} as referenced by {@code from}: in its own tree, else in the root plan. */
        static Ref resolve(Resource from, String id, Map<Ref, ?> known) {
            Ref own = of(from, id);
            Ref inRoot = new Ref(PlanPath.ROOT, id);
            return !known.containsKey(own) && known.containsKey(inRoot) ? inRoot : own;
        }

        static String tree(String plan) {
            int dot = plan.indexOf('.');
            return dot < 0 ? plan : plan.substring(0, dot);
        }
    }

    /** A workspace, the plan that owns it, and whether it is being deleted. */
    private record Placement(String plan, boolean deleting, WorkspaceView view) {}

    /** Failed attempts of a task and when the last one ended. */
    private record Attempts(int count, Instant lastEnd) {
        static final Attempts NONE = new Attempts(0, null);
    }
}
