package org.taskplan.server.metrics;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.time.Duration;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import org.taskplan.server.admission.AdmissionHook.Phase;
import org.taskplan.server.admission.AdmissionMetrics;
import org.taskplan.server.operators.reconcile.ControllerMetrics;

/**
 * The Micrometer meters of the server (PRD-technical.md, Observability), exported on {@code /actuator/prometheus}. Names use
 * dots; Prometheus shows them with underscores and the unit suffix Micrometer adds.
 *
 * <ul>
 *   <li>{@code taskplan.api.requests} (timer, tags {@code verb}, {@code type}, {@code status}): API latency per verb and type.
 *       Verbs are {@code get}, {@code list}, {@code create}, {@code replace}, {@code patch}, {@code delete}, or the HTTP method
 *       for other API paths. Unknown types share the {@code unknown} tag.
 *   <li>{@code taskplan.watch.requests} (counter, tag {@code status}): watch requests opened; their lifetime is not timed.
 *   <li>{@code taskplan.watch.subscribers} and {@code taskplan.revision.latest} (gauges, see {@link MetricsConfiguration}).
 *   <li>{@code taskplan.revisions} (counter, tag {@code type}): committed writes; its rate is the revision rate.
 *   <li>{@code taskplan.claim.conflicts} (counter): creates of a {@code lease} refused with 409.
 *   <li>{@code taskplan.admission.hook} (timer, tags {@code hook}, {@code phase}, {@code outcome}): latency per hook, and its
 *       rejections, errors and timeouts through the outcome tag.
 *   <li>{@code taskplan.operator.queue.depth} (gauge), {@code taskplan.operator.reconcile} (timer, tags {@code controller},
 *       {@code result}), {@code taskplan.operator.leader} (gauge, 1 while leading): the built-in controllers.
 *   <li>{@code taskplan.scheduling.latency} (timer): from a taskrun's creation (its binding) to its start.
 *   <li>{@code taskplan.taskrun.outcomes} (counter, tag {@code phase}) and {@code taskplan.taskrun.duration} (timer, tag
 *       {@code phase}): finished runs, from the taskrun's {@code startTime} to {@code endTime}.
 *   <li>{@code taskplan.workspaces} (gauge, tags {@code pool}, {@code phase}): workspaces per pool and phase.
 * </ul>
 */
public final class TaskplanMetrics implements AdmissionMetrics, ControllerMetrics {

    static final String API_REQUESTS = "taskplan.api.requests";
    static final String WATCH_REQUESTS = "taskplan.watch.requests";
    static final String REVISIONS = "taskplan.revisions";
    static final String CLAIM_CONFLICTS = "taskplan.claim.conflicts";
    static final String ADMISSION_HOOK = "taskplan.admission.hook";
    static final String QUEUE_DEPTH = "taskplan.operator.queue.depth";
    static final String RECONCILE = "taskplan.operator.reconcile";
    static final String LEADER = "taskplan.operator.leader";
    static final String SCHEDULING_LATENCY = "taskplan.scheduling.latency";
    static final String TASKRUN_OUTCOMES = "taskplan.taskrun.outcomes";
    static final String TASKRUN_DURATION = "taskplan.taskrun.duration";
    static final String WORKSPACES = "taskplan.workspaces";

    private final MeterRegistry registry;
    private final Map<String, AtomicInteger> queueDepths = new ConcurrentHashMap<>();
    private final Map<String, AtomicInteger> leaders = new ConcurrentHashMap<>();
    private final Map<String, AtomicInteger> workspaces = new ConcurrentHashMap<>();

    public TaskplanMetrics(MeterRegistry registry) {
        this.registry = registry;
    }

    /** The registry the meters are registered in. */
    public MeterRegistry registry() {
        return registry;
    }

    /** One API request finished. */
    public void apiRequest(String verb, String type, int status, Duration latency) {
        Timer.builder(API_REQUESTS)
                .description("API request latency per verb and type")
                .tags("verb", verb, "type", type, "status", Integer.toString(status))
                .publishPercentileHistogram()
                .register(registry)
                .record(latency);
    }

    /** One watch request was answered with {@code status} (the stream itself is not timed). */
    public void watchRequest(int status) {
        Counter.builder(WATCH_REQUESTS)
                .description("watch requests answered, by status")
                .tag("status", Integer.toString(status))
                .register(registry)
                .increment();
    }

    /** A lease create was refused because the task was already claimed (409). */
    public void claimConflict() {
        Counter.builder(CLAIM_CONFLICTS)
                .description("lease creates refused with 409 (the task was already claimed)")
                .register(registry)
                .increment();
    }

    /** One committed write of a resource of {@code type}. */
    public void revision(String type) {
        Counter.builder(REVISIONS)
                .description("committed writes, by resource type")
                .tag("type", type)
                .register(registry)
                .increment();
    }

    @Override
    public void hookReviewed(String hook, Phase phase, Outcome outcome, Duration latency) {
        Timer.builder(ADMISSION_HOOK)
                .description("admission hook review latency, with the outcome")
                .tags(
                        "hook",
                        hook,
                        "phase",
                        phase.name().toLowerCase(Locale.ROOT),
                        "outcome",
                        outcome.name().toLowerCase(Locale.ROOT))
                .publishPercentileHistogram()
                .register(registry)
                .record(latency);
    }

    @Override
    public void queueDepth(String controller, int depth) {
        cell(queueDepths, controller, QUEUE_DEPTH, "depth of the controller's work queue", "controller")
                .set(depth);
    }

    @Override
    public void reconcileFinished(String controller, Duration latency, boolean failed) {
        Timer.builder(RECONCILE)
                .description("reconcile latency per controller")
                .tags("controller", controller, "result", failed ? "failed" : "ok")
                .publishPercentileHistogram()
                .register(registry)
                .record(latency);
    }

    @Override
    public void leadership(String controller, boolean leader) {
        cell(leaders, controller, LEADER, "1 while this replica leads the controller", "controller")
                .set(leader ? 1 : 0);
    }

    /** The scheduling latency of one taskrun: from its creation to its start. */
    void schedulingLatency(Duration latency) {
        Timer.builder(SCHEDULING_LATENCY)
                .description("taskrun creation (binding) to start")
                .publishPercentileHistogram()
                .register(registry)
                .record(latency);
    }

    /** One taskrun reached the terminal {@code phase}; {@code duration} is null when its times are missing. */
    void runFinished(String phase, Duration duration) {
        Counter.builder(TASKRUN_OUTCOMES)
                .description("finished taskruns, by outcome")
                .tag("phase", phase)
                .register(registry)
                .increment();
        if (duration != null) {
            Timer.builder(TASKRUN_DURATION)
                    .description("taskrun duration from start to end, by outcome")
                    .tag("phase", phase)
                    .publishPercentileHistogram()
                    .register(registry)
                    .record(duration);
        }
    }

    /**
     * The number of workspaces of {@code pool} in {@code phase}, as a cell the caller adjusts. The gauge is registered once
     * per pool and phase.
     */
    AtomicInteger workspaceCount(String pool, String phase) {
        return workspaces.computeIfAbsent(
                pool + '\0' + phase,
                key -> register(
                        WORKSPACES,
                        "workspaces per pool and phase",
                        new AtomicInteger(),
                        "pool",
                        pool,
                        "phase",
                        phase));
    }

    /** The gauge cell for {@code key} of {@code cells}, registering its gauge the first time. */
    private AtomicInteger cell(
            Map<String, AtomicInteger> cells, String key, String name, String description, String tag) {
        return cells.computeIfAbsent(key, k -> register(name, description, new AtomicInteger(), tag, k));
    }

    /** Registers a gauge over {@code value} with the given key/value tags. */
    private AtomicInteger register(String name, String description, AtomicInteger value, String... tags) {
        Gauge.builder(name, value, AtomicInteger::get)
                .description(description)
                .tags(tags)
                .register(registry);
        return value;
    }
}
