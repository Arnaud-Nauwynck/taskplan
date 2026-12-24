package org.taskplan.server.operators.scheduler;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.taskplan.server.core.Resource;
import tools.jackson.databind.JsonNode;

/**
 * The pure part of the scheduler (PRD.md, Scheduling cycle; PRD.md, Retries, timeouts and stuck runs): filter, score and
 * backoff, with no I/O. The shape follows the kube-scheduler framework: {@link Filter} plugins reject workspaces, and
 * {@link Scorer} plugins rank the workspaces that remain. {@link #DEFAULT_FILTERS} and {@link #DEFAULT_SCORERS} are the
 * built-in ones.
 */
public final class SchedulerRules {

    /** Label set to {@code "pending"} on a task no workspace can take yet. */
    public static final String PENDING_LABEL = "scheduling";

    /** Label holding the reason of a pending task (see {@link Reason}). */
    public static final String REASON_LABEL = "schedulingReason";

    /** Label set to {@code "exhausted"} on a task that has used up its {@code maxAttempts}; cleared by a human. */
    public static final String SCHEDULE_LABEL = "schedule";

    /** Value of {@link #SCHEDULE_LABEL} for an exhausted task. */
    public static final String EXHAUSTED = "exhausted";

    /**
     * Label holding the number of failed taskruns a task had when it was last marked exhausted. It stays when a human
     * clears {@link #SCHEDULE_LABEL}: those failures no longer count against {@code maxAttempts}.
     */
    public static final String FORGIVEN_LABEL = "scheduleForgivenFailures";

    /** Default {@code maxAttempts} when the task does not set one. */
    public static final int DEFAULT_MAX_ATTEMPTS = 3;

    /** The first backoff; it doubles per failed attempt. */
    public static final Duration BASE_BACKOFF = Duration.ofMinutes(1);

    /** The backoff ceiling. */
    public static final Duration MAX_BACKOFF = Duration.ofHours(1);

    /** Priority assumed for a task without one: the lowest. */
    private static final int LOWEST_PRIORITY = 4;

    private static final Set<String> WAITING = Set.of("backlog", "unstarted");

    private static final String MODE_PULL = "pull";
    private static final String MODE_PUSH = "push";
    private static final String POOL_LABEL = "pool";
    private static final String PHASE_IDLE = "idle";
    private static final Set<String> OPEN = Set.of("backlog", "unstarted", "started");

    /** Why a pending task has no workspace. */
    public enum Reason {
        /** No workspace matches the task's {@code workspaceSelector} (or its pool is a pull pool). */
        NO_MATCHING_WORKSPACE("no-matching-workspace"),
        /** Matching workspaces exist, but none is idle with its usage free. */
        NO_IDLE_WORKSPACE("no-idle-workspace"),
        /** Matching idle workspaces exist, but their checkout does not cover the task's {@code paths}. */
        PATHS_NOT_COVERED("paths-not-covered"),
        /** The task has no {@code shellCommand}, so no runner can execute it; no workspace is looked for. */
        NO_SHELL_COMMAND("no-shell-command");

        private final String wire;

        Reason(String wire) {
            this.wire = wire;
        }

        /** The label value. */
        public String wire() {
            return wire;
        }
    }

    /** A workspace as the scheduler reads it. */
    public record WorkspaceView(
            String id,
            String host,
            String phase,
            Map<String, String> labels,
            List<String> sparsePaths,
            int reuseCount,
            boolean readWriteBusy,
            boolean readOnlyBusy) {

        /** The pool this workspace belongs to ({@code labels.pool}), or null. */
        public String pool() {
            return labels.get(POOL_LABEL);
        }

        /** The same workspace in another phase. */
        public WorkspaceView withPhase(String newPhase) {
            return new WorkspaceView(id, host, newPhase, labels, sparsePaths, reuseCount, readWriteBusy, readOnlyBusy);
        }

        static WorkspaceView of(Resource workspace) {
            JsonNode body = workspace.body();
            JsonNode usage = body.path("usage");
            boolean readWrite = text(usage.path("readWrite")) != null;
            boolean readOnly =
                    usage.path("readOnly").isArray() && !usage.path("readOnly").isEmpty();
            return new WorkspaceView(
                    workspace.id(),
                    text(body.path("host")),
                    text(body.path("phase")),
                    workspace.labels(),
                    strings(body.path("sparsePaths")),
                    body.path("reuseCount").asInt(0),
                    readWrite,
                    readOnly);
        }
    }

    /**
     * A task to place.
     *
     * @param resource the task
     * @param selector its {@code workspaceSelector}, non-empty
     * @param paths its {@code paths}
     * @param parentWorkspace the {@code workspace} of its parent task (its last workspace), or null
     */
    public record TaskView(
            Resource resource, Map<String, String> selector, List<String> paths, String parentWorkspace) {

        static TaskView of(Resource task, Resource parent) {
            Map<String, String> selector = new HashMap<>();
            JsonNode raw = task.body().path("workspaceSelector");
            raw.properties().forEach(e -> selector.put(e.getKey(), e.getValue().asString()));
            String parentWorkspace = parent == null ? null : text(parent.body().path("workspace"));
            return new TaskView(task, selector, strings(task.body().path("paths")), parentWorkspace);
        }
    }

    /**
     * Facts shared by the filters and scorers of one task.
     *
     * @param pools the mode of each pool (the default is {@code push})
     * @param busyPerHost how many workspaces of each host are bound or in use
     */
    public record Context(Map<String, String> pools, Map<String, Integer> busyPerHost) {}

    /** A filter: the reason a workspace is rejected for a task, if it is. */
    @FunctionalInterface
    public interface Filter {
        Optional<Reason> reject(TaskView task, WorkspaceView workspace, Context context);
    }

    /** A scorer: a higher score is a better workspace. */
    @FunctionalInterface
    public interface Scorer {
        long score(TaskView task, WorkspaceView workspace, Context context);
    }

    /** The built-in filters, in the order they run. */
    public static final List<Filter> DEFAULT_FILTERS = List.of(
            // the selector: every entry must equal the workspace field or label of that name
            (task, ws, ctx) -> task.selector().entrySet().stream()
                            .allMatch(e -> e.getValue().equals(selectorValue(ws, e.getKey())))
                    ? Optional.empty()
                    : Optional.of(Reason.NO_MATCHING_WORKSPACE),
            // only push pools are bound by the scheduler; pull pools are claimed by their runners
            (task, ws, ctx) -> MODE_PULL.equals(ctx.pools().getOrDefault(ws.pool(), MODE_PUSH))
                    ? Optional.of(Reason.NO_MATCHING_WORKSPACE)
                    : Optional.empty(),
            (task, ws, ctx) -> PHASE_IDLE.equals(ws.phase()) ? Optional.empty() : Optional.of(Reason.NO_IDLE_WORKSPACE),
            // a task is read-write: the workspace must have no reader and no writer
            (task, ws, ctx) ->
                    ws.readWriteBusy() || ws.readOnlyBusy() ? Optional.of(Reason.NO_IDLE_WORKSPACE) : Optional.empty(),
            (task, ws, ctx) ->
                    covers(ws.sparsePaths(), task.paths()) ? Optional.empty() : Optional.of(Reason.PATHS_NOT_COVERED));

    /** The built-in scorers: affinity with the parent's workspace, warm cache, then the least-loaded host. */
    public static final List<Scorer> DEFAULT_SCORERS = List.of(
            (task, ws, ctx) -> ws.id().equals(task.parentWorkspace()) ? 100 : 0,
            (task, ws, ctx) -> Math.min(ws.reuseCount(), 5) * 10L,
            (task, ws, ctx) -> -5L * ctx.busyPerHost().getOrDefault(ws.host(), 0));

    private SchedulerRules() {}

    /**
     * The workspaces that pass every filter, best first. Ties are broken by workspace id, so the choice is deterministic.
     */
    public static List<WorkspaceView> rank(
            TaskView task,
            List<WorkspaceView> workspaces,
            Context context,
            List<Filter> filters,
            List<Scorer> scorers) {
        List<WorkspaceView> passing = new ArrayList<>();
        for (WorkspaceView ws : workspaces) {
            if (firstRejection(task, ws, context, filters).isEmpty()) {
                passing.add(ws);
            }
        }
        passing.sort(Comparator.<WorkspaceView>comparingLong(ws -> -total(task, ws, context, scorers))
                .thenComparing(WorkspaceView::id));
        return passing;
    }

    /**
     * Why no workspace takes {@code task}: the reason of the workspace that got furthest through the filters, so a
     * selector mismatch on every workspace reads as {@link Reason#NO_MATCHING_WORKSPACE}.
     */
    public static Reason pendingReason(
            TaskView task, List<WorkspaceView> workspaces, Context context, List<Filter> filters) {
        Reason best = Reason.NO_MATCHING_WORKSPACE;
        int bestProgress = -1;
        for (WorkspaceView ws : workspaces) {
            Optional<Rejection> rejection = firstRejection(task, ws, context, filters);
            if (rejection.isPresent() && rejection.get().index() > bestProgress) {
                bestProgress = rejection.get().index();
                best = rejection.get().reason();
            }
        }
        return best;
    }

    /**
     * Whether a task has used up its attempts. A failed taskrun counts as one attempt; the task holds no counter.
     *
     * @param failedAttempts the task's taskruns in phase {@code failed}
     * @param maxAttempts the task's {@code maxAttempts}, or {@link #DEFAULT_MAX_ATTEMPTS}
     */
    public static boolean exhausted(int failedAttempts, int maxAttempts) {
        return failedAttempts >= maxAttempts;
    }

    /**
     * The instant before which a task with {@code failedAttempts} failed taskruns is not scheduled again: the last failed
     * run's {@code endTime} plus {@code min(1 min x 2^(attempts - 1), 1 h)}.
     */
    public static Instant notBefore(int failedAttempts, Instant lastFailedEnd) {
        if (failedAttempts <= 0 || lastFailedEnd == null) {
            return Instant.MIN;
        }
        int exponent = Math.min(failedAttempts - 1, 6);
        Duration backoff = BASE_BACKOFF.multipliedBy(1L << exponent);
        if (backoff.compareTo(MAX_BACKOFF) > 0) {
            backoff = MAX_BACKOFF;
        }
        return lastFailedEnd.plus(backoff);
    }

    /** Priority of a task, lower is more urgent; a task without one comes last. */
    public static int priority(Resource task) {
        JsonNode node = task.body().path("priority");
        return node.isInt() ? node.asInt() : LOWEST_PRIORITY;
    }

    /** The value of a selector key for a workspace: {@code host}, {@code repository}, {@code baseRef} or a label. */
    static String selectorValue(WorkspaceView ws, String key) {
        return switch (key) {
            case "host" -> ws.host();
            case "phase" -> ws.phase();
            default -> ws.labels().get(key);
        };
    }

    /**
     * Whether a task has something for a runner to execute: a non-blank {@code shellCommand} string. The runner ignores
     * any other JSON type, so binding such a task would leave its workspace held.
     */
    public static boolean hasShellCommand(Resource task) {
        JsonNode command = task.body().path("shellCommand");
        return command.isString() && !command.asString().isBlank();
    }

    /** Whether every path is equal to, or below, one of the sparse paths; no sparse paths means the whole checkout. */
    static boolean covers(List<String> sparsePaths, List<String> paths) {
        if (sparsePaths.isEmpty()) {
            return true;
        }
        for (String path : paths) {
            boolean covered = sparsePaths.stream().anyMatch(sp -> path.equals(sp) || path.startsWith(sp + "/"));
            if (!covered) {
                return false;
            }
        }
        return true;
    }

    private record Rejection(int index, Reason reason) {}

    private static Optional<Rejection> firstRejection(
            TaskView task, WorkspaceView ws, Context ctx, List<Filter> filters) {
        for (int i = 0; i < filters.size(); i++) {
            Optional<Reason> reason = filters.get(i).reject(task, ws, ctx);
            if (reason.isPresent()) {
                return Optional.of(new Rejection(i, reason.get()));
            }
        }
        return Optional.empty();
    }

    private static long total(TaskView task, WorkspaceView ws, Context ctx, List<Scorer> scorers) {
        long sum = 0;
        for (Scorer scorer : scorers) {
            sum += scorer.score(task, ws, ctx);
        }
        return sum;
    }

    /** Whether a task is in a state the scheduler may bind (open). */
    public static boolean isOpen(String status) {
        return status == null || OPEN.contains(status);
    }

    /** Whether a task is open and not started yet; a task without a status is unstarted. */
    static boolean isWaiting(String status) {
        return status == null || WAITING.contains(status);
    }

    static String text(JsonNode node) {
        return node == null || node.isMissingNode() || node.isNull() ? null : node.asString();
    }

    private static List<String> strings(JsonNode node) {
        List<String> out = new ArrayList<>();
        if (node != null && node.isArray()) {
            node.forEach(item -> out.add(item.asString()));
        }
        return out;
    }
}
