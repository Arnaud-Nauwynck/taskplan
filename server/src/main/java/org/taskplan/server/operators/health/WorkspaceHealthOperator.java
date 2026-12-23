package org.taskplan.server.operators.health;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.taskplan.server.core.ApiException;
import org.taskplan.server.core.ApiExceptions.NotFoundException;
import org.taskplan.server.core.ApiExceptions.VersionConflictException;
import org.taskplan.server.core.ListResult;
import org.taskplan.server.core.Resource;
import org.taskplan.server.core.ResourceKey;
import org.taskplan.server.operators.client.ApiClient;
import org.taskplan.server.operators.client.ApiClient.ListOptions;
import org.taskplan.server.operators.reconcile.LeaderElection;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * The built-in workspace health operator (PRD.md, Scheduling: a workspace lease expires, the workspace is marked broken, its
 * tasks become ready again elsewhere). Each cycle reads a snapshot of workspaces, leases, tasks and taskruns.
 *
 * <p>A workspace becomes {@code broken} when:
 *
 * <ul>
 *   <li>its runner is lost: it has no live lease (an expired lease is absent from every list) and either this operator saw
 *       the lease before, or the workspace was not written for {@link #LEASE_GRACE} (server time, so the runner clock does
 *       not matter). A {@code draining} workspace with nothing left on it is a graceful shutdown and is left alone;
 *   <li>or its last {@link #MAX_CONSECUTIVE_FAILURES} finished taskruns all failed, while it is {@code idle} or
 *       {@code cleaning}. Runs that failed as {@code stuck} or were canceled do not count. The label
 *       {@link #FAILURES_LABEL} remembers the last run counted, so a reprovisioned workspace starts afresh.
 * </ul>
 *
 * <p>Then, on every cycle while the workspace is broken, so that a crash in the middle is repaired by the next cycle:
 *
 * <ol>
 *   <li>when the runner is lost, its {@code pending} and {@code running} taskruns are set to {@code failed} with reason
 *       {@code stuck} (taskplan-hde.17), which counts as an attempt and drives the scheduler's backoff;
 *   <li>the task leases of the affected tasks are released;
 *   <li>the open tasks bound to it are unbound, and a {@code started} one goes back to {@code unstarted}.
 * </ol>
 *
 * A broken workspace with a live runner only loses the bindings that have no active run. Reprovisioning (runner) and
 * deletion (pool operator) are not done here. A {@code draining} workspace gets no new binding from the scheduler, which
 * only binds {@code idle} ones.
 *
 * <p>Runs as the {@code system:workspace-health} principal, and leads through the lease {@code operator.workspace-health}.
 */
public final class WorkspaceHealthOperator implements AutoCloseable {

    /** The operator name: its leader lease is {@code operator.workspace-health}. */
    public static final String NAME = "workspace-health";

    /** How long a workspace never seen with a lease may stay without one, from its last write. */
    public static final Duration LEASE_GRACE = Duration.ofSeconds(30);

    /** Consecutive failed taskruns that break a workspace. */
    public static final int MAX_CONSECUTIVE_FAILURES = 3;

    /** Workspace label: the id of the last failed taskrun that was counted when the workspace was broken. */
    public static final String FAILURES_LABEL = "healthFailedRun";

    private static final Logger LOG = LoggerFactory.getLogger(WorkspaceHealthOperator.class);
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final int PAGE_SIZE = 500;
    private static final Set<String> OPEN = Set.of("backlog", "unstarted", "started");
    private static final Set<String> ACTIVE_RUN = Set.of("pending", "running");

    private final ApiClient api;
    private final Clock clock;
    private final LeaderElection election;
    private final Duration period;
    private final ScheduledExecutorService executor;
    /** Expiry of the workspace leases seen in the last cycles; in memory only, {@link #LEASE_GRACE} covers a restart. */
    private final Map<Ref, Instant> seenLeases = new HashMap<>();

    /**
     * @param api the client, running as {@code system:workspace-health}
     * @param clock the server clock
     * @param election the leader election, or {@code null} for a single replica that always leads
     * @param period the delay between two cycles
     */
    public WorkspaceHealthOperator(ApiClient api, Clock clock, LeaderElection election, Duration period) {
        this.api = api;
        this.clock = clock;
        this.election = election;
        this.period = period;
        this.executor = Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread thread = new Thread(runnable, "taskplan-workspace-health");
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

    private void tickSafely() {
        try {
            if (election == null || election.tick()) {
                runCycle();
            }
        } catch (RuntimeException e) {
            LOG.warn("workspace health cycle failed", e);
        }
    }

    /** One health cycle over a fresh snapshot. */
    public synchronized void runCycle() {
        Instant now = clock.instant();
        // workspaces first: a lease taken after this list is then in the lease list
        List<Resource> workspaces = listAll("workspace");
        if (workspaces.isEmpty()) {
            seenLeases.clear();
            return;
        }
        Map<Ref, Instant> live = new HashMap<>();
        for (Resource lease : listAll("lease")) {
            if ("workspace".equals(text(lease, "resourceType"))) {
                live.put(
                        new Ref(lease.plan(), lease.id()),
                        lease.expireTime() == null ? Instant.MAX : lease.expireTime());
            }
        }
        seenLeases.putAll(live);
        List<Resource> tasks = listAll("task");
        List<Resource> runs = listAll("taskrun");

        Map<Ref, Instant> stillKnown = new HashMap<>();
        for (Resource workspace : workspaces) {
            Ref ref = new Ref(workspace.plan(), workspace.id());
            Instant expiry = seenLeases.get(ref);
            if (expiry != null) {
                stillKnown.put(ref, expiry);
            }
            try {
                reconcile(workspace, live.containsKey(ref), expiry, tasks, runs, now);
            } catch (VersionConflictException conflict) {
                LOG.debug("workspace {} or one of its resources changed; retrying next cycle", workspace.id());
            } catch (ApiException e) {
                LOG.warn("health of workspace {} failed: {}", workspace.id(), e.getMessage());
            }
        }
        seenLeases.keySet().retainAll(stillKnown.keySet());
    }

    private void reconcile(
            Resource workspace,
            boolean leased,
            Instant seenExpiry,
            List<Resource> tasks,
            List<Resource> runs,
            Instant now) {
        String phase = text(workspace, "phase");
        List<Resource> boundTasks = tasks.stream()
                .filter(task -> workspace.id().equals(text(task, "workspace")))
                .filter(task -> isUnder(task.plan(), workspace.plan()))
                .filter(WorkspaceHealthOperator::isOpen)
                .toList();
        List<Resource> ownRuns = runs.stream()
                .filter(run -> workspace.id().equals(text(run, "workspace")))
                .filter(run -> isUnder(run.plan(), workspace.plan()))
                .toList();
        List<Resource> activeRuns =
                ownRuns.stream().filter(WorkspaceHealthOperator::isActive).toList();

        boolean broken = "broken".equals(phase);
        boolean lost = !leased
                && (broken
                        || seenExpiry != null
                        || !now.isBefore(lastWrite(workspace).plus(LEASE_GRACE)));
        if (lost && "draining".equals(phase) && boundTasks.isEmpty() && activeRuns.isEmpty() && !inUse(workspace)) {
            return;
        }

        if (!broken) {
            if (lost) {
                markBroken(workspace, null);
                LOG.info("workspace {} is broken: its runner lease expired", workspace.id());
            } else if ("idle".equals(phase) || "cleaning".equals(phase)) {
                String lastFailed = repeatedFailure(workspace, ownRuns);
                if (lastFailed == null) {
                    return;
                }
                markBroken(workspace, lastFailed);
                LOG.info(
                        "workspace {} is broken: {} consecutive failed taskruns",
                        workspace.id(),
                        MAX_CONSECUTIVE_FAILURES);
            } else {
                return;
            }
        } else if (lost && inUse(workspace)) {
            markBroken(workspace, null);
        }

        Map<Ref, Resource> affected = new LinkedHashMap<>();
        if (lost) {
            // runs first: the scheduler needs the failed attempt before the task can be bound again
            Instant end = seenExpiry != null && seenExpiry.isBefore(now) ? seenExpiry : now;
            for (Resource run : activeRuns) {
                fail(run, end);
                // a pull runner's task is not bound: it is known only through its run
                String taskId = text(run, "task");
                tasks.stream()
                        .filter(task -> task.id().equals(taskId))
                        .filter(task -> isUnder(task.plan(), workspace.plan()))
                        .filter(WorkspaceHealthOperator::isOpen)
                        .filter(task -> text(task, "workspace") == null
                                || workspace.id().equals(text(task, "workspace")))
                        .forEach(task -> affected.put(new Ref(task.plan(), task.id()), task));
            }
            boundTasks.forEach(task -> affected.put(new Ref(task.plan(), task.id()), task));
        } else {
            boundTasks.stream()
                    .filter(task ->
                            activeRuns.stream().noneMatch(run -> task.id().equals(text(run, "task"))))
                    .forEach(task -> affected.put(new Ref(task.plan(), task.id()), task));
        }
        for (Resource task : affected.values()) {
            try {
                requeue(task);
            } catch (ApiException e) {
                // the workspace stays broken, so the next cycle tries again
                LOG.warn("requeue of task {} failed: {}", task.id(), e.getMessage());
            }
        }
    }

    /** Sets the phase to {@code broken}; a lost or failing workspace holds no run any more. */
    private void markBroken(Resource workspace, String lastFailedRun) {
        ObjectNode patch = JSON.createObjectNode();
        patch.put("phase", "broken");
        if (inUse(workspace)) {
            ObjectNode usage = patch.putObject("usage");
            usage.putNull("readWrite");
            usage.putArray("readOnly");
        }
        if (lastFailedRun != null) {
            patch.putObject("labels").put(FAILURES_LABEL, lastFailedRun);
        }
        api.patch(ResourceKey.of(workspace), patch, workspace.version());
    }

    private void fail(Resource run, Instant end) {
        ObjectNode patch = JSON.createObjectNode();
        patch.put("phase", "failed");
        patch.put("reason", "stuck");
        patch.put("endTime", end.toString());
        api.patch(ResourceKey.of(run), patch, run.version());
    }

    /** Releases the claim of a task, then unbinds it and makes a started one unstarted again. */
    private void requeue(Resource snapshot) {
        try {
            api.delete(new ResourceKey("lease", snapshot.plan(), snapshot.id()), null);
        } catch (NotFoundException expired) {
            LOG.debug("task {} holds no live lease", snapshot.id());
        }
        // read again: the ready operator labels the task as soon as its claim goes
        Resource task = api.get(ResourceKey.of(snapshot));
        String bound = text(task, "workspace");
        if (!isOpen(task) || (bound != null && !bound.equals(text(snapshot, "workspace")))) {
            return;
        }
        ObjectNode patch = JSON.createObjectNode();
        if (text(task, "workspace") != null) {
            patch.putNull("workspace");
        }
        if ("started".equals(text(task, "status"))) {
            patch.put("status", "unstarted");
        }
        if (!patch.isEmpty()) {
            api.patch(ResourceKey.of(task), patch, task.version());
            LOG.info("task {} requeued", task.id());
        }
    }

    /**
     * The id of the latest run when the last {@link #MAX_CONSECUTIVE_FAILURES} finished runs of the workspace all failed, else
     * null.
     */
    private static String repeatedFailure(Resource workspace, List<Resource> ownRuns) {
        List<Resource> finished = ownRuns.stream()
                .filter(run -> "succeeded".equals(text(run, "phase"))
                        || ("failed".equals(text(run, "phase")) && !"stuck".equals(text(run, "reason"))))
                .sorted(Comparator.comparing(WorkspaceHealthOperator::endTime).thenComparing(Resource::version))
                .toList();
        String marker = workspace.labels().get(FAILURES_LABEL);
        for (int i = 0; marker != null && i < finished.size(); i++) {
            if (finished.get(i).id().equals(marker)) {
                finished = finished.subList(i + 1, finished.size());
                break;
            }
        }
        if (finished.size() < MAX_CONSECUTIVE_FAILURES) {
            return null;
        }
        List<Resource> last = finished.subList(finished.size() - MAX_CONSECUTIVE_FAILURES, finished.size());
        return last.stream().allMatch(run -> "failed".equals(text(run, "phase")))
                ? last.getLast().id()
                : null;
    }

    /** Whether a task is open; {@code status} is optional, and a task without one is open, as for the scheduler. */
    private static boolean isOpen(Resource task) {
        String status = text(task, "status");
        return status == null || OPEN.contains(status);
    }

    private static boolean isActive(Resource run) {
        String phase = text(run, "phase");
        return phase != null && ACTIVE_RUN.contains(phase);
    }

    private static Instant endTime(Resource run) {
        String end = text(run, "endTime");
        try {
            return end == null ? run.updatedTime() : Instant.parse(end);
        } catch (RuntimeException e) {
            return run.updatedTime();
        }
    }

    private static Instant lastWrite(Resource resource) {
        return resource.updatedTime() == null ? Instant.EPOCH : resource.updatedTime();
    }

    private static boolean inUse(Resource workspace) {
        JsonNode usage = workspace.body().path("usage");
        return usage.path("readWrite").isString() || !usage.path("readOnly").isEmpty();
    }

    /** Whether {@code plan} is {@code ancestor} or one of its sub-plans. */
    private static boolean isUnder(String plan, String ancestor) {
        return plan.equals(ancestor) || plan.startsWith(ancestor + ".");
    }

    private static String text(Resource resource, String field) {
        JsonNode node = resource.body().path(field);
        return node.isString() ? node.stringValue() : null;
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

    /** A resource of one type, by plan and id: ids repeat across top-level plan trees. */
    private record Ref(String plan, String id) {}
}
