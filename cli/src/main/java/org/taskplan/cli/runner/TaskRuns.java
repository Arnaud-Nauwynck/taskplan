package org.taskplan.cli.runner;

import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;
import org.taskplan.cli.runner.Runner.RunRef;
import org.taskplan.cli.runner.ShellExecutor.Outcome;
import org.taskplan.cli.runner.ShellExecutor.Result;
import org.taskplan.cli.runner.ShellExecutor.RunContext;
import org.taskplan.cli.runner.WorkspaceUsage.Access;
import org.taskplan.cli.runner.WorkspaceUsage.Admission;
import org.taskplan.cli.trace.SpanExporter;
import org.taskplan.cli.trace.TraceContext;
import org.taskplan.cli.vcs.GitFiles;
import org.taskplan.client.Json;
import org.taskplan.client.api.ApiClient;
import org.taskplan.client.api.ApiClient.ListOptions;
import org.taskplan.client.api.ApiException;
import org.taskplan.client.api.ListPage;
import org.taskplan.client.model.Resource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * The life of the tasks bound to a workspace, run by the {@code shell} executor (PRD.md, Runner side, steps 2 to 4).
 *
 * <p>For the first claimable task of an idle workspace, in priority then age order: claim it (a lease with the task's id under
 * the runner's principal, its taskrun is created {@code pending}, then the task moves to {@code started}; in this order, so
 * that a task this runner started always has a run, by which {@link Runner} and the health operator find it when the runner
 * dies); admit the workspace
 * read-write and set the taskrun {@code running}; run the task's {@code shellCommand} with {@code bash -lc} in the slot
 * directory, under the run timeout and the run context ({@code TASKPLAN_*}). While it runs the task lease is renewed every TTL/3, and
 * the run is canceled when the task is set to {@code canceled}, when its taskrun is set to {@code canceled}, or when the
 * runner stops. It is also stopped when the runner loses the lease of the workspace: the taskrun is then {@code failed}
 * with reason {@code stuck} and the task set back to {@code unstarted}, still bound, since the server lets only the holder
 * of a workspace lease unbind its tasks. Then it reports: the taskrun gets its phase, {@code exitCode} and {@code endTime}; a succeeded task is
 * completed with {@code closeReason} done, the output summary (the tail of the command output) and the files changed against
 * the pool's {@code baseRef}; any other run puts the task back to {@code unstarted} with its workspace unbound. Last, the task
 * lease is released and the workspace usage too, which sends the workspace to {@code cleaning}, where the work is kept.
 * When the server refuses to complete the task (a required review, or another admission hook), the task stays
 * {@code started} with its outputs, gets the label {@code review=required} so that it is not run again, and a comment says
 * why.
 *
 * <p>In a {@code pull} pool, {@link #pullOne} claims the work instead: the first ready runner task whose workspace selector matches
 * the workspace labels, left unbound, with the workspace recorded on the lease. The rest of the run is the same.
 *
 * <p>Only {@code shellCommand} is executed: it is a privileged field, while {@code spec} can be written by any agent
 * (PRD.md, Privileged task fields). A task without one is left alone, with a {@code task.skipped} warning the first time this
 * runner passes over it.
 *
 * <p>Output is kept in {@code <root>/runs/<taskrun-id>.log} on the runner's host, for the runner's retention, and uploaded
 * from there as {@code log} artifacts of the taskrun while the command runs ({@link OutputChunks}); the taskrun's
 * {@code outputRef} is the first chunk. The task lease is renewed until the uploads have ended.
 *
 * <p>The taskrun carries the finalizer {@code runner.taskplan/cleanup} while it runs. Deleting it, or its workspace,
 * cancels the run and requeues the task; the finalizer of a deleted taskrun stays until {@link Runner} has cleaned the
 * workspace.
 *
 * <p>Called from the reconcile thread of one workspace only.
 */
final class TaskRuns {

    /** The {@code executor} of the taskruns made here. */
    static final String SHELL = "shell";

    private static final String STATUS = "status";
    private static final String STARTED = "started";
    private static final String UNSTARTED = "unstarted";
    private static final String COMPLETED = "completed";
    private static final String CANCELED = "canceled";
    private static final String WORKSPACE_FIELD = "workspace";
    private static final String WORKSPACE_SELECTOR = "workspaceSelector";
    private static final String READY_SELECTOR = "ready=true";
    private static final String SHELL_COMMAND = "shellCommand";
    private static final String REVIEW_LABEL = "review";
    /** Changed files named in the comment of a refused completion whose outputs could not be stored. */
    private static final int COMMENT_FILES = 100;
    /** Candidates tried per pull round, shuffled first (as {@code next --claim} does). */
    static final int CANDIDATES = 5;
    /** Priority ascending, then age, then id: the order the tasks are offered in. */
    private static final Comparator<Resource> ORDER = Comparator.comparingInt(TaskRuns::priority)
            .thenComparing(Resource::createdTime, Comparator.nullsLast(Comparator.naturalOrder()))
            .thenComparing(Resource::id);

    private static final String PHASE = "phase";
    private static final String RUNNING = "running";
    private static final String SUCCEEDED = "succeeded";
    private static final String FAILED = "failed";
    /**
     * How often the partial output chunk is published while a command runs: the live tail lags by at most this. Each publish is
     * one artifact, so a slow trickle of output costs one artifact per period at most.
     */
    static final Duration PUBLISH_PERIOD = Duration.ofSeconds(5);
    /** Extra lifetime of the run token past the run timeout. */
    private static final Duration TOKEN_MARGIN = Duration.ofMinutes(5);
    /** The longest pause between two attempts of a request that did not reach the server. */
    private static final Duration RETRY = Duration.ofSeconds(1);
    /** A request retried that long is logged again every this many attempts. */
    private static final int RETRY_LOG_EVERY = 30;

    private final ApiClient api;
    private final Runner.Config config;
    private final RunnerLog log;
    private final Clock clock;
    private final ShellExecutor shell;
    private final String serverUrl;
    private final RunTokens tokens;
    private final BiConsumer<String, RunRef> recordRun;
    private final BooleanSupplier stopping;
    private final Predicate<String> holdsWorkspace;
    /** Where taskrun spans go, or null when no collector is configured (the trace id is still stored on the taskrun). */
    private final SpanExporter exporter;
    /** The tasks already warned about for having no command, by plan and id; shared by the slot threads. */
    private final Set<String> warnedNoCommand = ConcurrentHashMap.newKeySet();

    /**
     * @param shell runs the commands
     * @param serverUrl {@code TASKPLAN_URL} of the runs
     * @param tokens issues the run tokens, or null to give the runs no token
     * @param recordRun told which read-write run used a workspace, so that its work is kept when the workspace is cleaned
     * @param stopping whether the runner is stopping: the run in progress is then canceled and its task requeued
     * @param holdsWorkspace whether the runner holds the lease of a workspace: the run on one it lost is canceled
     */
    TaskRuns(
            ApiClient api,
            Runner.Config config,
            RunnerLog log,
            Clock clock,
            ShellExecutor shell,
            String serverUrl,
            RunTokens tokens,
            BiConsumer<String, RunRef> recordRun,
            BooleanSupplier stopping,
            Predicate<String> holdsWorkspace) {
        this.api = Objects.requireNonNull(api, "api");
        this.config = Objects.requireNonNull(config, "config");
        this.log = Objects.requireNonNull(log, "log");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.shell = Objects.requireNonNull(shell, "shell");
        this.serverUrl = Objects.requireNonNull(serverUrl, "serverUrl");
        this.tokens = tokens;
        this.recordRun = Objects.requireNonNull(recordRun, "recordRun");
        this.stopping = Objects.requireNonNull(stopping, "stopping");
        this.holdsWorkspace = Objects.requireNonNull(holdsWorkspace, "holdsWorkspace");
        this.exporter = SpanExporter.fromEnv(System.getenv()).orElse(null);
    }

    /**
     * Runs the first claimable task bound to the workspace, when the workspace is idle. Returns once that run has ended, or at
     * once when there is nothing to run.
     *
     * @param dir the slot directory
     * @param pool the workspace-pool, as read from the server
     * @return whether a command was run; a failed run unbinds its task, so it is not offered here again by itself
     * @throws InterruptedException when the runner's thread is interrupted; the run in progress is then canceled first
     */
    boolean runOne(String workspace, Path dir, JsonNode pool) throws InterruptedException {
        if (stopping.getAsBoolean() || !isIdle(workspace)) {
            return false;
        }
        for (Resource task : candidates(workspace)) {
            Claim claim = claim(task, workspace);
            if (claim != null) {
                return runClaimed(task, claim, workspace, dir, pool);
            }
        }
        return false;
    }

    /**
     * Pull mode (PRD.md, Actors and execution modes, mode (c)): when the workspace is idle, claims the first ready runner task
     * whose {@code workspaceSelector} matches the workspace labels, then runs it as {@link #runOne} does. The task is not bound
     * (its {@code workspace} stays unset); the lease records the workspace instead. Like {@code next --claim}, the first
     * {@link #CANDIDATES} candidates are shuffled so that slots of one runner, and runners of one pool, collide less; a lost
     * round is retried by the next call.
     *
     * @param pool the workspace-pool, as read from the server
     */
    void pullOne(String workspace, Path dir, JsonNode pool) throws InterruptedException {
        if (stopping.getAsBoolean()) {
            return;
        }
        Resource current = api.get(config.plan(), Runner.WORKSPACE, workspace);
        if (current.deletionTime() != null || !"idle".equals(text(current, PHASE))) {
            return;
        }
        List<Resource> candidates = pullCandidates(labelsOf(current));
        List<Resource> head = new ArrayList<>(candidates.subList(0, Math.min(CANDIDATES, candidates.size())));
        Collections.shuffle(head);
        for (Resource task : head) {
            Claim claim = claim(task, workspace);
            if (claim != null) {
                runClaimed(task, claim, workspace, dir, pool);
                return;
            }
        }
    }

    private boolean isIdle(String workspace) {
        Resource current = api.get(config.plan(), Runner.WORKSPACE, workspace);
        return current.deletionTime() == null
                && "idle".equals(current.additionalProperties().get(PHASE));
    }

    /** The tasks bound to the workspace that wait to start, lowest priority number first, then the oldest. */
    private List<Resource> candidates(String workspace) {
        ListOptions options =
                ListOptions.subtreeOf(config.plan(), Runner.TASK, null, WORKSPACE_FIELD + "=" + workspace);
        return readRunnable(options, task -> true);
    }

    /**
     * The ready runner tasks this workspace can run: unbound, unstarted, with a command, and a {@code workspaceSelector} that
     * every entry of which matches the workspace labels. Lowest priority number first, then the oldest.
     */
    private List<Resource> pullCandidates(Map<String, String> labels) {
        ListOptions options = ListOptions.subtreeOf(config.plan(), Runner.TASK, READY_SELECTOR, null);
        return readRunnable(options, task -> isUnbound(task) && selects(task, labels));
    }

    private List<Resource> readRunnable(ListOptions options, Predicate<Resource> filter) {
        List<Resource> tasks = new ArrayList<>();
        String token = null;
        do {
            ListPage page = api.list(token == null ? options : options.withContinue(token));
            for (Resource task : page.items()) {
                if (!unstarted(task) || !filter.test(task)) {
                    continue;
                }
                if (hasCommand(task)) {
                    tasks.add(task);
                } else {
                    warnNoCommand(task);
                }
            }
            token = page.continueToken();
        } while (token != null);
        tasks.sort(ORDER);
        return tasks;
    }

    /** Warns, the first time only, that a task offered to this runner is skipped because it has nothing to run. */
    private void warnNoCommand(Resource task) {
        if (warnedNoCommand.add(task.plan() + "/" + task.id())) {
            log.warn(
                    "task.skipped",
                    "task",
                    task.id(),
                    "plan",
                    task.plan(),
                    "message",
                    "no shellCommand: the shell executor never runs spec");
        }
    }

    /** Whether a bound task waits for its runner: it has not started and has a command. */
    static boolean isRunnable(Resource task) {
        return unstarted(task) && hasCommand(task);
    }

    /** A task without a status is unstarted: the ready computation reads it so. */
    private static boolean unstarted(Resource task) {
        String status = text(task, STATUS);
        return status == null || UNSTARTED.equals(status);
    }

    private static boolean hasCommand(Resource task) {
        String command = text(task, SHELL_COMMAND);
        return command != null && !command.isBlank();
    }

    private static boolean isUnbound(Resource task) {
        String bound = text(task, WORKSPACE_FIELD);
        return bound == null || bound.isBlank();
    }

    /** Whether the task has a non-empty {@code workspaceSelector} that every entry of matches the labels. */
    static boolean selects(Resource task, Map<String, String> labels) {
        if (!(task.additionalProperties().get(WORKSPACE_SELECTOR) instanceof Map<?, ?> selector)
                || selector.isEmpty()) {
            return false;
        }
        return selector.entrySet().stream()
                .allMatch(e -> e.getKey() instanceof String key
                        && e.getValue() instanceof String value
                        && value.equals(labels.get(key)));
    }

    /** The labels of a workspace: the metadata labels the server keeps apart from the body. */
    static Map<String, String> labelsOf(Resource workspace) {
        return workspace.labels() == null ? Map.of() : workspace.labels();
    }

    /**
     * A claimed task: the command to run, its {@code pending} taskrun, the trace of that run and the {@link System#nanoTime}
     * at which its lease was asked for.
     */
    private record Claim(String command, Resource run, TraceContext trace, long leasedNanos) {}

    /**
     * Takes the task: its lease, with the workspace recorded on it, then its {@code pending} taskrun, then its status
     * {@code started}. The task must be unbound or bound to this workspace.
     *
     * @return null when another runner holds the task, it is no longer ready, it is bound elsewhere, or it changed since it was read
     */
    private Claim claim(Resource task, String workspace) {
        ObjectNode lease = Json.mapper().createObjectNode();
        lease.put("id", task.id());
        lease.put("resourceType", Runner.TASK);
        lease.put("ttl", config.ttl().toString());
        lease.put(WORKSPACE_FIELD, workspace);
        long leasedNanos = System.nanoTime();
        try {
            api.create(task.plan(), Runner.LEASE, lease);
        } catch (ApiException e) {
            if (e.status() == 409) {
                log.info("task.claim.refused", "task", task.id(), "workspace", workspace, "message", e.getMessage());
                return null;
            }
            throw e;
        }
        Claim claim = null;
        try {
            // Read again: the listed task may be older than the lease just taken.
            Resource current = api.get(task.plan(), Runner.TASK, task.id());
            String status = text(current, STATUS);
            if (status != null && !UNSTARTED.equals(status)) {
                releaseLease(task.plan(), task.id());
                log.info("task.claim.refused", "task", task.id(), "workspace", workspace, "status", status);
                return null;
            }
            String bound = text(current, WORKSPACE_FIELD);
            if (bound != null && !bound.isBlank() && !bound.equals(workspace)) {
                releaseLease(task.plan(), task.id());
                log.info("task.claim.refused", "task", task.id(), "workspace", workspace, "boundTo", bound);
                return null;
            }
            // The command may have been cleared since the list.
            if (!hasCommand(current)) {
                releaseLease(task.plan(), task.id());
                log.info("task.claim.refused", "task", task.id(), "workspace", workspace, "message", "no shellCommand");
                return null;
            }
            claim = createTaskrun(current, workspace, leasedNanos);
            ObjectNode patch = Json.mapper().createObjectNode();
            patch.put(STATUS, STARTED);
            api.patch(task.plan(), Runner.TASK, task.id(), patch, current.version());
        } catch (ApiException e) {
            if (claim != null) {
                // Not an attempt: nothing ran.
                cancelTaskrun(claim.run());
            }
            releaseLease(task.plan(), task.id());
            if (e.status() == 409) {
                log.info("task.claim.refused", "task", task.id(), "workspace", workspace, "message", e.getMessage());
                return null;
            }
            throw e;
        }
        log.info("task.claimed", "task", task.id(), "workspace", workspace);
        return claim;
    }

    /** Creates the {@code pending} taskrun of a task that is being claimed. */
    private Claim createTaskrun(Resource task, String workspace, long leasedNanos) {
        ObjectNode body = Json.mapper().createObjectNode();
        body.put("task", task.id());
        body.put(WORKSPACE_FIELD, workspace);
        body.put("executor", SHELL);
        String command = text(task, SHELL_COMMAND);
        body.put("command", command);
        body.put("access", "readWrite");
        body.put(PHASE, "pending");
        // One trace per taskrun: its id is stored on the taskrun and handed to the executors as TRACEPARENT.
        TraceContext trace = TraceContext.newRoot(exporter != null);
        body.put("traceId", trace.traceId());
        body.putArray("finalizers").add(CleanupFinalizer.NAME);
        // In the task's plan: a run in the runner's plan could not refer to a task of a sub-plan.
        return new Claim(command, api.create(task.plan(), Runner.TASKRUN, body), trace, leasedNanos);
    }

    /** Ends a taskrun that never ran; a failure is logged, so that the rest of the claim is still undone. */
    private void cancelTaskrun(Resource run) {
        String runId = run.id();
        try {
            finishTaskrun(run.plan(), runId, CANCELED, "error", null, clock.instant());
        } catch (ApiException e) {
            log.error("taskrun.cancel.failed", "taskrun", runId, "status", e.status(), "message", e.getMessage());
        }
    }

    /**
     * Admits the workspace, runs the command and reports; undoes the claim when it cannot.
     *
     * @return whether the command was run and its run reported
     */
    private boolean runClaimed(Resource task, Claim claim, String workspace, Path dir, JsonNode pool)
            throws InterruptedException {
        Resource run = claim.run();
        String runId = run.id();
        try {
            Admission admission = untilAccepted(
                    "admission",
                    task.id(),
                    () -> new WorkspaceUsage(api, config.plan()).tryAdmit(workspace, runId, Access.READ_WRITE));
            if (admission != Admission.ADMITTED) {
                // Not an attempt: the taskrun records that nothing ran, and the task is offered again.
                log.info("task.deferred", "task", task.id(), "workspace", workspace, "admission", admission.name());
                Instant end = clock.instant();
                untilDone(
                        "taskrun.end", task.id(), () -> finishTaskrun(run.plan(), runId, CANCELED, "error", null, end));
                untilDone("task.unclaim", task.id(), () -> unclaim(task.plan(), task.id()));
                untilDone("lease.release", task.id(), () -> releaseLease(task.plan(), task.id()));
                return false;
            }
            recordRun.accept(workspace, new RunRef(run.plan(), runId, task.id()));
            execute(task, claim, workspace, dir, pool);
            return true;
        } catch (ApiException e) {
            log.error(
                    "task.run.failed",
                    "task",
                    task.id(),
                    "workspace",
                    workspace,
                    "status",
                    e.status(),
                    "message",
                    e.getMessage());
            untilDone("usage.release", task.id(), () -> releaseUsage(workspace, runId));
            untilDone("lease.release", task.id(), () -> releaseLease(task.plan(), task.id()));
            untilDone("task.unclaim", task.id(), () -> unclaim(task.plan(), task.id()));
            return false;
        }
    }

    /**
     * Makes a request until the server takes or refuses it: one that did not reach the server, or met a server that cannot
     * serve for now, is made again. The call must be safe to repeat, since a lost response hides that it was applied.
     *
     * @throws InterruptedException when the thread is interrupted between two attempts
     */
    private <T> T untilAccepted(String what, String taskId, Supplier<T> call) throws InterruptedException {
        for (int attempt = 0; ; attempt++) {
            try {
                return call.get();
            } catch (UncheckedIOException | ApiException e) {
                if (!isTransient(e) || Thread.currentThread().isInterrupted()) {
                    throw e;
                }
                if (attempt % RETRY_LOG_EVERY == 0) {
                    log.warn("request.retried", "request", what, "task", taskId, "message", messageOf(e));
                }
            }
            Thread.sleep(retryPause());
        }
    }

    private void untilDone(String what, String taskId, Runnable call) throws InterruptedException {
        untilAccepted(what, taskId, () -> {
            call.run();
            return null;
        });
    }

    private Duration retryPause() {
        Duration beat = config.heartbeatPeriod();
        return beat.compareTo(RETRY) < 0 ? beat : RETRY;
    }

    /** Whether the same request may succeed later: a transport error, or a server or proxy that cannot serve for now. */
    private static boolean isTransient(RuntimeException e) {
        return e instanceof UncheckedIOException
                || e instanceof ApiException refusal
                        && List.of(429, 502, 503, 504).contains(refusal.status());
    }

    /** Runs the command of a taskrun that is admitted, then reports and releases everything it holds. */
    private void execute(Resource task, Claim claim, String workspace, Path dir, JsonNode pool)
            throws InterruptedException {
        Resource run = claim.run();
        TraceContext trace = claim.trace();
        String taskPlan = task.plan();
        String taskId = task.id();
        String runId = run.id();
        Instant start = clock.instant();
        ObjectNode running = Json.mapper().createObjectNode();
        running.put(PHASE, RUNNING);
        running.put("startTime", start.toString());
        untilAccepted("taskrun.start", taskId, () -> api.patch(run.plan(), Runner.TASKRUN, runId, running, null));
        log.info("taskrun.running", "taskrun", runId, "task", taskId, "workspace", workspace);

        // The base of the run's changes: the commit the slot is checked out at, as the slot is a detached worktree.
        String base = startCommit(dir, pool, taskId);
        Duration timeout = ShellExecutor.timeout(text(task, "timeout"), Json.text(pool.get("runTimeout")));
        String token = tokens == null
                ? null
                : untilAccepted("run.token", taskId, () -> tokens.forRun(taskPlan, timeout.plus(TOKEN_MARGIN)));
        RunContext context = new RunContext(taskId, taskPlan, serverUrl, token, runId, trace);
        Path output = config.root().resolve("runs").resolve(runId.replace(':', '-') + ".log");
        Supervision supervision;
        try {
            Files.createDirectories(output.getParent());
            try (OutputChunks sink = new OutputChunks(
                    api,
                    run.plan(),
                    runId,
                    taskId,
                    log,
                    artifactId -> setOutputRef(run.plan(), runId, artifactId),
                    output)) {
                supervision = supervise(
                        shell.start(claim.command(), dir, context, timeout, sink),
                        taskPlan,
                        taskId,
                        runId,
                        workspace,
                        sink,
                        claim.leasedNanos());
            }
        } catch (UncheckedIOException | java.io.IOException e) {
            supervision = new Supervision(null, false, false, false, false, false, false, false, messageOf(e));
        }
        try {
            report(task, run, workspace, dir, base, supervision, start);
            exportRunSpan(task, run, workspace, trace, start, supervision);
        } finally {
            // Restored last: an interrupted thread sends no request.
            if (supervision.interrupted()) {
                Thread.currentThread().interrupt();
            }
        }
    }

    /**
     * Exports the span of a taskrun, from its start to now, when a collector is configured. It is the root of the trace
     * stored on the taskrun: the spans of the command are its children. A failed export is not reported.
     */
    private void exportRunSpan(
            Resource task, Resource run, String workspace, TraceContext trace, Instant start, Supervision supervision) {
        if (exporter == null || !trace.sampled()) {
            return;
        }
        Result result = supervision.result();
        boolean succeeded = result != null && result.outcome() == Outcome.EXITED && result.exitCode() == 0;
        Map<String, Object> attributes = new LinkedHashMap<>();
        attributes.put("taskplan.task", task.id());
        attributes.put("taskplan.taskrun", run.id());
        attributes.put("taskplan.workspace", workspace);
        if (result != null && result.outcome() == Outcome.EXITED) {
            attributes.put("process.exit.code", result.exitCode());
        }
        SpanExporter.Span span = new SpanExporter.Span(
                "taskrun", trace, null, SpanExporter.KIND_INTERNAL, start, clock.instant(), attributes, !succeeded);
        exporter.export("taskplan-runner", List.of(span));
    }

    /** The commit HEAD of the slot points to before the run, else the pool's {@code baseRef}, with a warning. */
    private String startCommit(Path dir, JsonNode pool, String taskId) {
        try {
            return GitFiles.headCommit(dir);
        } catch (java.io.IOException e) {
            log.warn("outputFiles.base", "task", taskId, "message", messageOf(e));
            return Json.text(pool.path("template").get("baseRef"));
        }
    }

    /** What happened to a run while it was watched. */
    private record Supervision(
            Result result,
            boolean canceled,
            boolean deleted,
            boolean stopped,
            boolean leaseLost,
            boolean leaseExpired,
            boolean workspaceLost,
            boolean interrupted,
            String error) {}

    /** Why a running command must be stopped, as read from the server. */
    private enum Cancellation {
        NONE,
        /** The task or its taskrun is set to {@code canceled}. */
        CANCELED,
        /** The taskrun or its workspace is being deleted: the run stops, the task is offered again. */
        DELETED
    }

    /** Writes the id of the first output chunk to the taskrun's {@code outputRef}; a failure is logged, the run goes on. */
    private void setOutputRef(String taskrunPlan, String runId, String artifactId) {
        ObjectNode patch = Json.mapper().createObjectNode();
        patch.put("outputRef", artifactId);
        try {
            api.patch(taskrunPlan, Runner.TASKRUN, runId, patch, null);
        } catch (ApiException | UncheckedIOException e) {
            log.warn("taskrun.outputRef.failed", "taskrun", runId, "message", e.getMessage());
        }
    }

    /**
     * Waits for the command. Every {@link #PUBLISH_PERIOD} the partial output chunk is published, so that a live tail follows
     * the run. Every TTL/3 the task lease is renewed and a cancellation is checked. The command is killed when the task or the
     * taskrun is canceled, the taskrun or the workspace is deleted, the lease is lost, or the runner stops. A renewal that
     * does not reach the server is tried again; the lease counts as lost only once its TTL has passed since the last renewal.
     * Returns only after the command has ended and its output is uploaded or given up; while the uploads end, the lease is
     * still renewed, and a runner that stops gives up retrying them.
     */
    private Supervision supervise(
            ShellExecutor.Execution execution,
            String taskPlan,
            String taskId,
            String runId,
            String workspace,
            OutputChunks output,
            long leasedNanos) {
        CompletableFuture<Result> done = new CompletableFuture<>();
        AtomicBoolean ended = new AtomicBoolean();
        Thread.ofVirtual().name("run-await").start(() -> {
            try {
                Result exit = execution.await();
                ended.set(true);
                output.awaitDrained();
                done.complete(exit);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                done.completeExceptionally(e);
            } catch (RuntimeException e) {
                done.completeExceptionally(e);
            }
        });
        boolean canceled = false;
        boolean deleted = false;
        boolean stopped = false;
        boolean leaseLost = false;
        boolean leaseExpired = false;
        boolean workspaceLost = false;
        boolean interrupted = false;
        String error = null;
        Result result = null;
        long beatNanos = config.heartbeatPeriod().toNanos();
        long publishNanos = PUBLISH_PERIOD.toNanos();
        // Short, so that a shutdown, which does not interrupt this thread, is seen at once.
        long wait = 200;
        long ttlNanos = config.ttl().toNanos();
        long retryNanos = retryPause().toNanos();
        long lastRenewed = leasedNanos;
        // From the claim, not from now: a start delayed by an unreachable server renews at once.
        long nextBeat = leasedNanos + beatNanos;
        long lastPublish = System.nanoTime();
        while (result == null && error == null) {
            try {
                result = done.get(wait, TimeUnit.MILLISECONDS);
            } catch (TimeoutException e) {
                if (ended.get()) {
                    // Only the uploads are left: the outcome of the command is settled.
                    if (stopping.getAsBoolean()) {
                        output.abandon();
                    }
                    if (!leaseLost && System.nanoTime() - nextBeat >= 0) {
                        nextBeat = System.nanoTime() + beatNanos;
                        renewLease(taskPlan, taskId, workspace);
                    }
                    continue;
                }
                if (!stopped && stopping.getAsBoolean()) {
                    stopped = true;
                    execution.cancel();
                }
                if (!workspaceLost && !holdsWorkspace.test(workspace)) {
                    workspaceLost = true;
                    log.warn("taskrun.workspaceLost", "taskrun", runId, "task", taskId, "workspace", workspace);
                    execution.cancel();
                }
                if (System.nanoTime() - lastPublish >= publishNanos) {
                    lastPublish = System.nanoTime();
                    output.publish();
                }
                long now = System.nanoTime();
                if (leaseLost || now - nextBeat < 0) {
                    continue;
                }
                nextBeat = now + beatNanos;
                Renewal renewal = renewLease(taskPlan, taskId, workspace);
                if (renewal == Renewal.RENEWED) {
                    lastRenewed = now;
                    if (!canceled && !deleted) {
                        Cancellation cancellation = cancellation(taskPlan, taskId, runId, workspace);
                        if (cancellation != Cancellation.NONE) {
                            canceled = cancellation == Cancellation.CANCELED;
                            deleted = cancellation == Cancellation.DELETED;
                            log.info("taskrun.cancel", "taskrun", runId, "task", taskId);
                            execution.cancel();
                        }
                    }
                    continue;
                }
                leaseExpired = System.nanoTime() - lastRenewed >= ttlNanos;
                if (renewal == Renewal.LOST || leaseExpired) {
                    leaseLost = true;
                    log.warn("lease.lost", "task", taskId, "taskrun", runId);
                    execution.cancel();
                } else {
                    nextBeat = System.nanoTime() + retryNanos;
                }
            } catch (InterruptedException e) {
                // The runner's thread is interrupted on shutdown: the run is killed, and waited for.
                interrupted = true;
                output.abandon();
                if (!ended.get()) {
                    stopped = true;
                    execution.cancel();
                }
            } catch (ExecutionException e) {
                error = messageOf(e.getCause());
            }
        }
        return new Supervision(
                result, canceled, deleted, stopped, leaseLost, leaseExpired, workspaceLost, interrupted, error);
    }

    /** Writes the outcome of a run to the taskrun, the task, the lease and the usage. */
    private void report(
            Resource task,
            Resource run,
            String workspace,
            Path dir,
            String base,
            Supervision supervision,
            Instant start)
            throws InterruptedException {
        String taskPlan = task.plan();
        String taskId = task.id();
        String runId = run.id();
        Result result = supervision.result();
        String phase;
        String reason = null;
        String message = supervision.error();
        if (result == null) {
            phase = FAILED;
            reason = "error";
        } else if (supervision.canceled() || supervision.deleted() || supervision.stopped()) {
            phase = CANCELED;
            reason = "canceled";
        } else if (supervision.workspaceLost()) {
            phase = FAILED;
            reason = "stuck";
            message = "the workspace lease was lost during the run";
        } else if (supervision.leaseLost()) {
            phase = FAILED;
            reason = "stuck";
            message = "the task lease was lost during the run";
        } else if (result.outcome() == Outcome.TIMEOUT) {
            phase = FAILED;
            reason = "timeout";
        } else if (result.outcome() == Outcome.EXITED && result.exitCode() == 0) {
            phase = SUCCEEDED;
        } else {
            phase = FAILED;
            reason = "error";
        }
        Instant end = clock.instant();
        String endPhase = phase;
        String endReason = reason;
        Integer exitCode = result == null ? null : result.exitCode();
        untilDone("taskrun.end", taskId, () -> finishTaskrun(run.plan(), runId, endPhase, endReason, exitCode, end));
        log.info(
                "taskrun.finished",
                "taskrun",
                runId,
                "task",
                taskId,
                "phase",
                phase,
                "durationMs",
                Duration.between(start, end).toMillis());

        // Another workspace or an agent may have taken the task while the server was out of reach: it is theirs then.
        if (untilAccepted("lease.read", taskId, () -> takenOver(taskPlan, taskId, workspace))) {
            log.warn("task.taken", "task", taskId, "taskrun", runId);
        } else {
            if (SUCCEEDED.equals(phase)) {
                List<String> files = changedFiles(dir, base, taskId);
                completeTask(taskPlan, taskId, runId, result.tail(), files);
            } else if (!supervision.canceled() && (!supervision.leaseLost() || supervision.leaseExpired())) {
                // A canceled task keeps its status; a failed or interrupted run is offered again.
                untilDone("task.unclaim", taskId, () -> unclaim(taskPlan, taskId, !supervision.workspaceLost()));
            }
            untilDone("lease.release", taskId, () -> releaseLease(taskPlan, taskId));
        }
        if (message != null) {
            log.warn("taskrun.message", "taskrun", runId, "message", message);
        }
        // Last: the workspace goes to cleaning, which keeps the work of this run.
        untilDone("usage.release", taskId, () -> releaseUsage(workspace, runId));
    }

    /** Writes the end of a taskrun and drops its cleanup finalizer, unless it is being deleted. */
    private void finishTaskrun(
            String runPlan, String runId, String phase, String reason, Integer exitCode, Instant end) {
        ObjectNode patch = Json.mapper().createObjectNode();
        patch.put(PHASE, phase);
        patch.put("endTime", end.toString());
        if (exitCode != null) {
            patch.put("exitCode", exitCode.intValue());
        }
        if (reason != null) {
            patch.put("reason", reason);
        }
        for (int attempt = 1; ; attempt++) {
            try {
                Resource current = api.get(runPlan, Runner.TASKRUN, runId);
                Long expected = null;
                if (current.deletionTime() == null && CleanupFinalizer.isOn(current)) {
                    patch.set("finalizers", CleanupFinalizer.without(current));
                    expected = current.version();
                } else {
                    patch.remove("finalizers");
                }
                api.patch(runPlan, Runner.TASKRUN, runId, patch, expected);
                return;
            } catch (ApiException e) {
                if (e.status() == 404) {
                    // Removed by force: there is nothing left to report to.
                    return;
                }
                if (e.status() != 409 || attempt >= WorkspaceUsage.MAX_ATTEMPTS) {
                    throw e;
                }
            }
        }
    }

    /** Completes the task with its outputs; when the server refuses, sets it aside for a human. */
    private void completeTask(String taskPlan, String taskId, String runId, String tail, List<String> files)
            throws InterruptedException {
        ObjectNode outputs = Json.mapper().createObjectNode();
        outputs.put("outputSummary", tail == null ? "" : tail);
        ArrayNode outputFiles = outputs.putArray("outputFiles");
        files.forEach(outputFiles::add);
        ObjectNode completion = outputs.deepCopy();
        completion.put(STATUS, COMPLETED);
        completion.put("closeReason", "done");
        ApiException refusal =
                untilAccepted("task.complete", taskId, () -> updateStarted(taskPlan, taskId, current -> completion));
        if (refusal != null) {
            setAside(taskPlan, taskId, runId, outputs, refusal);
        }
    }

    /**
     * A succeeded task that cannot be completed must not run again: it stays {@code started}, which alone would make it
     * ready once its lease is gone, so it gets the label {@code review} (PRD.md, D8) along with its outputs. A comment
     * gives the reason, and the outputs too when the task does not take them.
     */
    private void setAside(String taskPlan, String taskId, String runId, ObjectNode outputs, ApiException refusal)
            throws InterruptedException {
        boolean stored = untilAccepted(
                        "task.setAside",
                        taskId,
                        () -> updateStarted(taskPlan, taskId, current -> withReviewLabel(current, outputs.deepCopy())))
                == null;
        boolean marked = stored
                || untilAccepted(
                                "task.setAside",
                                taskId,
                                () -> updateStarted(
                                        taskPlan,
                                        taskId,
                                        current -> withReviewLabel(
                                                current, Json.mapper().createObjectNode())))
                        == null;
        StringBuilder text = new StringBuilder("The run ")
                .append(runId)
                .append(" succeeded, but the server refused to complete the task: ")
                .append(messageOf(refusal))
                .append(
                        marked
                                ? "\n\nThe task stays started with the label review, so that it is not run again. A"
                                        + " planner or an admin completes it, or sets it back to unstarted for a new"
                                        + " attempt."
                                : "\n\nThe task could not be labeled review either: it may be run again.");
        if (!stored) {
            JsonNode files = outputs.path("outputFiles");
            text.append("\n\nThe outputs could not be stored on the task.\nChanged files (")
                    .append(files.size())
                    .append("):");
            for (int i = 0; i < Math.min(files.size(), COMMENT_FILES); i++) {
                text.append("\n- ").append(Json.text(files.get(i)));
            }
            text.append("\n\nOutput:\n").append(Json.text(outputs.get("outputSummary")));
        }
        untilDone("task.comment", taskId, () -> comment(taskPlan, taskId, text.toString()));
    }

    /** Adds the label {@code review=required} to the patch, unless the task already has a {@code review} label. */
    private static ObjectNode withReviewLabel(Resource task, ObjectNode patch) {
        if (task.labels() == null || !task.labels().containsKey(REVIEW_LABEL)) {
            patch.putObject("labels").put(REVIEW_LABEL, "required");
        }
        return patch;
    }

    private void comment(String taskPlan, String taskId, String text) {
        ObjectNode body = Json.mapper().createObjectNode();
        body.put("task", taskId);
        body.put("kind", "comment");
        body.put("body", text);
        try {
            api.create(taskPlan, "comment", body);
        } catch (ApiException e) {
            if (isTransient(e)) {
                throw e;
            }
            log.error("task.comment.failed", "task", taskId, "status", e.status(), "message", e.getMessage());
        }
    }

    /** The files changed in the slot since the base; none, with a warning, when git cannot tell. */
    private List<String> changedFiles(Path dir, String base, String taskId) {
        try {
            return GitFiles.changedFiles(dir, base);
        } catch (java.io.IOException e) {
            log.warn("outputFiles.unknown", "task", taskId, "message", messageOf(e));
            return List.of();
        }
    }

    /** Puts a started task back to {@code unstarted}, with no workspace. */
    private void unclaim(String taskPlan, String taskId) {
        unclaim(taskPlan, taskId, true);
    }

    /** As {@link #unclaim(String, String)}; without {@code unbind} the task keeps its workspace. */
    private void unclaim(String taskPlan, String taskId, boolean unbind) {
        ObjectNode patch = Json.mapper().createObjectNode();
        patch.put(STATUS, UNSTARTED);
        if (unbind) {
            patch.putNull(WORKSPACE_FIELD);
        }
        updateStarted(taskPlan, taskId, current -> patch);
    }

    /**
     * Patches the task when it is still {@code started}; a task changed by someone else is left as it is. Others write the
     * task too (the operators label it): after a version conflict it is read and patched again.
     *
     * @param patchOf the patch to apply to the task as read; an empty one sends nothing
     * @return the refusal of the server, or null when there is nothing left to do
     */
    private ApiException updateStarted(String taskPlan, String taskId, Function<Resource, ObjectNode> patchOf) {
        for (int attempt = 1; ; attempt++) {
            try {
                Resource current = api.get(taskPlan, Runner.TASK, taskId);
                if (!STARTED.equals(text(current, STATUS))) {
                    log.warn("task.changed", "task", taskId, "status", String.valueOf(text(current, STATUS)));
                    return null;
                }
                ObjectNode patch = patchOf.apply(current);
                if (!patch.isEmpty()) {
                    api.patch(taskPlan, Runner.TASK, taskId, patch, current.version());
                }
                return null;
            } catch (ApiException e) {
                if (isTransient(e)) {
                    throw e;
                }
                if (e.status() == 409 && attempt < WorkspaceUsage.MAX_ATTEMPTS) {
                    continue;
                }
                log.error("task.update.failed", "task", taskId, "status", e.status(), "message", e.getMessage());
                // A deleted task has nothing left to set.
                return e.status() == 404 ? null : e;
            }
        }
    }

    /** The outcome of one renewal of a task lease. */
    private enum Renewal {
        RENEWED,
        /** The lease is gone, or held by another principal or workspace. */
        LOST,
        /** The server could not be asked: nothing is known. */
        FAILED
    }

    private Renewal renewLease(String taskPlan, String taskId, String workspace) {
        ObjectNode patch = Json.mapper().createObjectNode();
        patch.put("ttl", config.ttl().toString());
        try {
            Resource lease = api.patch(taskPlan, Runner.LEASE, taskId, patch, null);
            // Another slot of this runner has the same principal.
            String holder = text(lease, WORKSPACE_FIELD);
            return holder == null || holder.equals(workspace) ? Renewal.RENEWED : Renewal.LOST;
        } catch (ApiException e) {
            if (e.status() == 404 || e.status() == 409) {
                return Renewal.LOST;
            }
            log.warn("heartbeat.failed", "task", taskId, "status", e.status(), "message", e.getMessage());
            return Renewal.FAILED;
        } catch (UncheckedIOException e) {
            log.warn("heartbeat.failed", "task", taskId, "message", messageOf(e));
            return Renewal.FAILED;
        }
    }

    /** Whether the task has a lease that is not the one of this workspace. */
    private boolean takenOver(String taskPlan, String taskId, String workspace) {
        try {
            return !workspace.equals(text(api.get(taskPlan, Runner.LEASE, taskId), WORKSPACE_FIELD));
        } catch (ApiException e) {
            if (e.status() == 404) {
                return false;
            }
            throw e;
        }
    }

    private Cancellation cancellation(String taskPlan, String taskId, String runId, String workspace) {
        try {
            if (CANCELED.equals(text(api.get(taskPlan, Runner.TASK, taskId), STATUS))) {
                return Cancellation.CANCELED;
            }
            // The run is in the plan of its task.
            Resource run = api.get(taskPlan, Runner.TASKRUN, runId);
            if (run.deletionTime() != null
                    || api.get(config.plan(), Runner.WORKSPACE, workspace).deletionTime() != null) {
                return Cancellation.DELETED;
            }
            return CANCELED.equals(text(run, PHASE)) ? Cancellation.CANCELED : Cancellation.NONE;
        } catch (ApiException e) {
            // Gone altogether, as after a forced removal.
            if (e.status() == 404) {
                return Cancellation.DELETED;
            }
            log.warn("cancel.check.failed", "task", taskId, "status", e.status(), "message", e.getMessage());
            return Cancellation.NONE;
        } catch (UncheckedIOException e) {
            log.warn("cancel.check.failed", "task", taskId, "message", messageOf(e));
            return Cancellation.NONE;
        }
    }

    private void releaseLease(String taskPlan, String taskId) {
        try {
            api.delete(taskPlan, Runner.LEASE, taskId, null);
        } catch (ApiException e) {
            if (isTransient(e)) {
                throw e;
            }
            if (e.status() != 404) {
                log.error("lease.release.failed", "task", taskId, "status", e.status(), "message", e.getMessage());
            }
        }
    }

    private void releaseUsage(String workspace, String runId) {
        try {
            new WorkspaceUsage(api, config.plan()).release(workspace, runId);
        } catch (ApiException e) {
            if (isTransient(e)) {
                throw e;
            }
            log.error(
                    "usage.release.failed",
                    "workspace",
                    workspace,
                    "taskrun",
                    runId,
                    "status",
                    e.status(),
                    "message",
                    e.getMessage());
        }
    }

    private static int priority(Resource task) {
        return task.additionalProperties().get("priority") instanceof Number number
                ? number.intValue()
                : Integer.MAX_VALUE;
    }

    private static String text(Resource resource, String field) {
        Object value = resource.additionalProperties().get(field);
        return value instanceof String string ? string : null;
    }

    private static String messageOf(Throwable e) {
        return e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
    }
}
