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
import org.taskplan.server.core.Resource;
import org.taskplan.server.core.ResourceKey;
import org.taskplan.server.core.TypeCatalog;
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
 * workspaces, workspace pools, tasks and taskruns, then binds every ready push task that has a {@code workspaceSelector}
 * to the best workspace that passes the filters, by a merge-patch of {@code workspace} with the task's {@code version}.
 *
 * <ul>
 *   <li>Order: priority, then age, then id.
 *   <li>A workspace bound by an open task, or in use, is not offered again, so one idle workspace is never bound twice,
 *       even by a cycle that runs before the runner has taken its lease.
 *   <li>A conflict on the bind (another writer changed the task) skips the task until the next cycle.
 *   <li>No candidate: the task gets {@code labels.scheduling=pending} and {@code labels.schedulingReason}.
 *   <li>Attempts: a task with {@code maxAttempts} failed taskruns gets {@code labels.schedule=exhausted} and is not bound
 *       again; a failed run delays the next bind by the backoff in {@link SchedulerRules#notBefore}.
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
        Map<String, String> pools = poolModes();
        List<Resource> workspaces = listAll(WORKSPACE_TYPE);
        List<Resource> tasks = listAll(TASK_TYPE);
        Map<String, Resource> tasksById = new HashMap<>();
        tasks.forEach(task -> tasksById.put(task.id(), task));
        Map<String, Attempts> attempts = failedAttempts(listAll(TASKRUN_TYPE));

        Map<String, WorkspaceView> views = new HashMap<>();
        workspaces.forEach(ws -> views.put(ws.id(), WorkspaceView.of(ws)));

        // a workspace is taken by every open task bound to it, and by a read-write run
        Set<String> taken = new HashSet<>();
        for (Resource task : tasks) {
            String bound = SchedulerRules.text(task.body().path("workspace"));
            if (bound != null
                    && SchedulerRules.isOpen(SchedulerRules.text(task.body().path("status")))) {
                taken.add(bound);
            }
        }
        for (WorkspaceView ws : views.values()) {
            if (ws.readWriteBusy() || ws.readOnlyBusy()) {
                taken.add(ws.id());
            }
        }
        Map<String, Integer> busyPerHost = new HashMap<>();
        for (String id : taken) {
            WorkspaceView ws = views.get(id);
            if (ws != null && ws.host() != null) {
                busyPerHost.merge(ws.host(), 1, Integer::sum);
            }
        }
        Context context = new Context(pools, busyPerHost);

        List<Resource> ready = tasks.stream()
                .filter(this::isCandidate)
                .sorted(Comparator.<Resource>comparingInt(SchedulerRules::priority)
                        .thenComparing(Resource::createdTime, Comparator.nullsLast(Comparator.naturalOrder()))
                        .thenComparing(Resource::id))
                .toList();

        int bound = 0;
        for (Resource task : ready) {
            Attempts used = attempts.getOrDefault(task.id(), Attempts.NONE);
            int maxAttempts = maxAttempts(task);
            if (SchedulerRules.exhausted(used.count(), maxAttempts)) {
                setLabels(task, Map.of(SchedulerRules.SCHEDULE_LABEL, SchedulerRules.EXHAUSTED));
                continue;
            }
            if (now.isBefore(SchedulerRules.notBefore(used.count(), used.lastEnd()))) {
                continue;
            }

            TaskView view = TaskView.of(task, parentOf(task, tasksById));
            List<WorkspaceView> free = new ArrayList<>();
            // a taken workspace is shown as busy, so the pending reason counts it as "no idle workspace"
            List<WorkspaceView> all = new ArrayList<>();
            for (WorkspaceView ws : views.values()) {
                if (taken.contains(ws.id())) {
                    all.add(ws.withPhase("busy"));
                } else {
                    all.add(ws);
                    free.add(ws);
                }
            }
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
                taken.add(chosen.id());
                if (chosen.host() != null) {
                    busyPerHost.merge(chosen.host(), 1, Integer::sum);
                }
                bound++;
            }
        }
        return bound;
    }

    /** A task the scheduler may place: ready, open, with a selector, unbound, not exhausted. */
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
        return task.body().path("workspaceSelector").isObject()
                && !task.body().path("workspaceSelector").isEmpty();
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

    /** Merge-patches the given labels, only when one of them differs from the task. */
    private void setLabels(Resource task, Map<String, String> wanted) {
        ObjectNode labels = JSON.createObjectNode();
        for (Map.Entry<String, String> entry : wanted.entrySet()) {
            if (!entry.getValue().equals(task.labels().get(entry.getKey()))) {
                labels.put(entry.getKey(), entry.getValue());
            }
        }
        if (labels.isEmpty()) {
            return;
        }
        ObjectNode patch = JSON.createObjectNode();
        patch.set("labels", labels);
        try {
            api.patch(ResourceKey.of(task), patch, null);
        } catch (ApiException e) {
            LOG.warn("setting scheduling labels on task {} failed: {}", task.id(), e.getMessage());
        }
    }

    private Map<String, String> poolModes() {
        Map<String, String> modes = new HashMap<>();
        for (Resource pool : listAll(WORKSPACE_POOL_TYPE)) {
            String mode = SchedulerRules.text(pool.body().path("mode"));
            modes.put(pool.id(), mode == null ? MODE_PUSH : mode);
        }
        return modes;
    }

    private static Resource parentOf(Resource task, Map<String, Resource> tasksById) {
        String parent = SchedulerRules.text(task.body().path("parent"));
        return parent == null ? null : tasksById.get(parent);
    }

    private static int maxAttempts(Resource task) {
        var node = task.body().path("maxAttempts");
        return node.isInt() ? node.asInt() : SchedulerRules.DEFAULT_MAX_ATTEMPTS;
    }

    /** Failed taskruns per task id, with the latest end time of a failed run. */
    private static Map<String, Attempts> failedAttempts(List<Resource> taskruns) {
        Map<String, Attempts> out = new HashMap<>();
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
                    task,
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
        ListOptions first = new ListOptions(TypeCatalog.ROOT_PLAN, type, false, true, null, null, PAGE_SIZE, null);
        String token = null;
        do {
            ListResult page = api.list(token == null ? first : first.withContinue(token));
            out.addAll(page.items());
            token = page.continueToken();
        } while (token != null);
        return out;
    }

    /** Failed attempts of a task and when the last one ended. */
    private record Attempts(int count, Instant lastEnd) {
        static final Attempts NONE = new Attempts(0, null);
    }
}
