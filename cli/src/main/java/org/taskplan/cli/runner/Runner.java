package org.taskplan.cli.runner;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import org.taskplan.client.Json;
import org.taskplan.client.api.ApiClient;
import org.taskplan.client.api.ApiClient.ListOptions;
import org.taskplan.client.api.ApiException;
import org.taskplan.client.api.ListPage;
import org.taskplan.client.informer.SharedInformer;
import org.taskplan.client.model.Resource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * The taskplan runner (kubelet analogue, PRD.md "Runner"): one process per pool and host, one workspace per slot.
 *
 * <p>{@link #start} runs these steps, using only the REST API and the watch stream:
 *
 * <ol>
 *   <li>read the {@code workspace-pool} to take the template (repository, baseRef, executors, ...);
 *   <li>for each slot {@code <host>/<pool>/slot-<n>}: register the {@code workspace} (or adopt the one already there on this
 *       host) and take its {@code lease} (named after the workspace, {@code resourceType: workspace});
 *   <li>heartbeat every TTL/3: renew each lease and mirror {@code lastHeartbeatTime} on its workspace;
 *   <li>provision each slot and keep it provisioned ({@link #reconcile}): at start, then every TTL/3; a workspace left
 *       {@code cleaning} by a read-write run has its work kept (branch or {@code artifact}) and its slot reset;
 *   <li>run one informer per slot on the tasks bound to that workspace ({@code fieldSelector=workspace=<id>}): it logs the
 *       bindings, and a bound task that can now run wakes the slot's loop, which runs it ({@link TaskRuns}). The loop also
 *       passes every TTL/3, should an event be missed, and at once after a run, to clean the workspace and take the next
 *       task. A {@code pull} slot claims unbound tasks, which this informer does not see: it finds them on those passes.
 * </ol>
 *
 * <p>Each workspace and each running taskrun carries the finalizer {@code runner.taskplan/cleanup}. A deleted workspace
 * stops its run; the runner then keeps the work found in the slot, removes the slot directory and the finalizers,
 * releases the lease (which may already be gone) and stops serving the deleted workspace.
 *
 * <p>Run logs and kept diffs older than the retention are deleted from the runner's root, at start and then every hour
 * ({@link Retention}).
 *
 * <p>A slot is never given up: one that could not be registered or leased at start, whose lease another principal took
 * (which cancels the run in progress) or whose workspace was deleted is registered and leased again, with a doubling
 * delay. When no slot is left and each one was refused {@link #MAX_RETRIES} times in a row, {@link #awaitNoSlotLeft}
 * returns, so that the process can exit and be restarted by its supervisor.
 *
 * <p>{@link #shutdown} (also run from the JVM shutdown hook) stops provisioning, the heartbeat and the informers, sets each
 * workspace that is not {@code broken} to {@code draining}, marked {@code drainReason: runnerShutdown} so that the pool
 * operator keeps it for the restarted runner, and then releases its lease. A runner killed without a shutdown lets its leases expire; the workspace
 * health operator then marks the workspaces broken. One restarted before that ends the runs it left itself
 * ({@link #recoverRuns}).
 *
 * <p>Thread model: one scheduled thread for heartbeats, one virtual thread per informer and one per slot for provisioning,
 * so that a long provisioning does not delay the heartbeats. Log lines are written to stderr through {@link RunnerLog}.
 */
public final class Runner {

    /** The resource type of a workspace. */
    static final String WORKSPACE = "workspace";

    /** The workspace field that tells why it is {@code draining}; absent when someone else drained it. */
    private static final String DRAIN_REASON = "drainReason";

    private static final String RUNNER_SHUTDOWN = "runnerShutdown";

    /** The resource type of a lease. */
    static final String LEASE = "lease";

    /** The resource type of a task. */
    static final String TASK = "task";

    /** The resource type of a workspace pool. */
    static final String WORKSPACE_POOL = "workspace-pool";

    /** The resource type of a task run. */
    static final String TASKRUN = "taskrun";

    /** The resource type of an artifact. */
    static final String ARTIFACT = "artifact";

    /** The most content the server takes inline in an artifact ({@code taskplan.artifact.maxInline}). */
    static final int MAX_INLINE_ARTIFACT = 256 * 1024;

    /** The most content of an uploaded artifact ({@code taskplan.artifact.maxSize}). */
    static final long MAX_ARTIFACT = 64L * 1024 * 1024;

    /** The field of a task naming its bound workspace. */
    static final String TASK_WORKSPACE_FIELD = "workspace";

    /** The attempts to take each slot again that must fail before a runner without any slot is reported. */
    static final int MAX_RETRIES = 5;

    /** How often the files past the retention are deleted. */
    private static final Duration RETENTION_PERIOD = Duration.ofHours(1);

    /** The longest delay between two attempts to take a slot again, unless the heartbeat period is longer. */
    private static final Duration MAX_RETRY_DELAY = Duration.ofMinutes(5);

    /** The pool {@code mode} in which runners claim their own work (PRD.md, Actors and execution modes, mode (c)). */
    static final String MODE_PULL = "pull";

    /**
     * The runner's settings.
     *
     * @param plan the plan the pool and its workspaces live in
     * @param pool the workspace-pool id
     * @param slots how many workspaces (slots) this runner serves
     * @param root the runner root directory; the path of slot {@code n} is {@code root/slots/<n>}
     * @param host the machine name; a workspace registered by another host is never adopted
     * @param labels the labels set on top of the pool template's labels (they win over {@code pool}, {@code os}, {@code arch})
     * @param ttl the lease lifetime; heartbeats run every ttl/3
     * @param retention how long run logs and kept diffs stay under the root; zero keeps them forever
     */
    public record Config(
            String plan,
            String pool,
            int slots,
            Path root,
            String host,
            Map<String, String> labels,
            Duration ttl,
            Duration retention) {

        /** The retention when none is set. */
        public static final Duration DEFAULT_RETENTION = Duration.ofDays(30);

        /** As the canonical constructor, with the {@link #DEFAULT_RETENTION}. */
        public Config(
                String plan, String pool, int slots, Path root, String host, Map<String, String> labels, Duration ttl) {
            this(plan, pool, slots, root, host, labels, ttl, DEFAULT_RETENTION);
        }

        public Config {
            Objects.requireNonNull(plan, "plan");
            Objects.requireNonNull(pool, "pool");
            Objects.requireNonNull(root, "root");
            Objects.requireNonNull(host, "host");
            Objects.requireNonNull(ttl, "ttl");
            Objects.requireNonNull(retention, "retention");
            if (retention.isNegative()) {
                throw new IllegalArgumentException("retention must not be negative, got " + retention);
            }
            labels = labels == null ? Map.of() : Map.copyOf(labels);
            if (slots < 1 || slots > 64) {
                throw new IllegalArgumentException("slots must be between 1 and 64, got " + slots);
            }
            if (ttl.compareTo(Duration.ofSeconds(3)) < 0) {
                throw new IllegalArgumentException("ttl must be at least 3s, got " + ttl);
            }
        }

        /** The heartbeat period: a third of the lease TTL. */
        public Duration heartbeatPeriod() {
            return ttl.dividedBy(3);
        }
    }

    private final ApiClient api;
    private final Config config;
    private final RunnerLog log;
    private final Clock clock;
    private final Object lifecycle = new Object();
    /** Keeps a heartbeat from taking again the lease of a workspace that is being forgotten. */
    private final Object leases = new Object();

    private final Provisioner provisioner;
    private final Map<String, Object> slotLocks = new ConcurrentHashMap<>();
    /** Ends the pause between two passes of a slot's loop, by workspace: released when a bound task can run. */
    private final Map<String, Semaphore> wakeups = new ConcurrentHashMap<>();
    /** The spec whose provisioning failed, by workspace: it is not tried again until the pool changes. */
    private final Map<String, Provisioner.Spec> failed = new ConcurrentHashMap<>();
    /** The workspaces seen once: a draining one is reactivated only when the runner starts. */
    private final Set<String> reconciled = ConcurrentHashMap.newKeySet();

    /** The workspaces whose runs left by a previous runner process were ended ({@link #recoverRuns}). */
    private final Set<String> recovered = ConcurrentHashMap.newKeySet();

    /** The last read-write run of each workspace, as told by {@link #recordRun}. */
    private final Map<String, RunRef> lastRuns = new ConcurrentHashMap<>();

    private final List<Thread> provisioning = new ArrayList<>(); // guarded by lifecycle
    /** The reconcile threads now in {@link TaskRuns}, which a shutdown does not interrupt. */
    private final Set<Thread> runningTasks = new HashSet<>(); // guarded by lifecycle

    /** The failed attempts in a row to take a slot again, by workspace. */
    private final Map<String, Integer> retries = new ConcurrentHashMap<>();

    private final CountDownLatch noSlotLeft = new CountDownLatch(1);

    /** The delay before the first attempt to take a slot again; shortened by tests. */
    Duration retryDelay;

    private final List<String> workspaces = new ArrayList<>();
    private final Set<String> held = ConcurrentHashMap.newKeySet();
    private final Map<String, SharedInformer<Resource>> informers = new LinkedHashMap<>();
    private ScheduledExecutorService heartbeats; // guarded by lifecycle
    private boolean started; // guarded by lifecycle
    private boolean stopped; // guarded by lifecycle

    /**
     * A task run that used a workspace.
     *
     * @param plan the plan of the taskrun
     * @param id the taskrun id
     * @param task the task id, or null for a run without a task
     */
    record RunRef(String plan, String id, String task) {}

    /** Runs the tasks bound to the workspaces; null when the runner does not run them (no server URL given). */
    private final TaskRuns taskRuns;

    /** A runner that only serves its workspaces: it runs no task. */
    public Runner(ApiClient api, Config config, RunnerLog log, Clock clock) {
        this(api, config, log, clock, new WorkspaceProvisioner(config.root()), null, null);
    }

    /**
     * A runner that also runs the tasks bound to its workspaces with the shell executor.
     *
     * @param serverUrl the server URL given to the runs as {@code TASKPLAN_URL}
     * @param tokens issues the run tokens, or null to give the runs none
     */
    public Runner(ApiClient api, Config config, RunnerLog log, Clock clock, String serverUrl, RunTokens tokens) {
        this(api, config, log, clock, new WorkspaceProvisioner(config.root()), serverUrl, tokens);
    }

    Runner(ApiClient api, Config config, RunnerLog log, Clock clock, Provisioner provisioner) {
        this(api, config, log, clock, provisioner, null, null);
    }

    Runner(
            ApiClient api,
            Config config,
            RunnerLog log,
            Clock clock,
            Provisioner provisioner,
            String serverUrl,
            RunTokens tokens) {
        this.provisioner = Objects.requireNonNull(provisioner, "provisioner");
        this.api = Objects.requireNonNull(api, "api");
        this.config = Objects.requireNonNull(config, "config");
        this.log = Objects.requireNonNull(log, "log");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.retryDelay = config.heartbeatPeriod();
        this.taskRuns = serverUrl == null
                ? null
                : new TaskRuns(
                        api,
                        config,
                        log,
                        clock,
                        new ShellExecutor(),
                        serverUrl,
                        tokens,
                        this::recordRun,
                        this::stopping,
                        held::contains);
        for (int n = 1; n <= config.slots(); n++) {
            workspaces.add(workspaceId(config.host(), config.pool(), n));
        }
    }

    /** The workspace id of slot {@code n}: {@code <host>/<pool>/slot-<n>}. */
    public static String workspaceId(String host, String pool, int n) {
        return host + "/" + pool + "/slot-" + n;
    }

    /** The workspace ids this runner serves, in slot order. */
    public List<String> workspaceIds() {
        return List.copyOf(workspaces);
    }

    /** The workspaces whose lease this runner currently holds. */
    public Set<String> heldWorkspaces() {
        return Set.copyOf(held);
    }

    /**
     * Registers the slots, takes their leases and starts the heartbeats, the informers and the provisioning, which goes on
     * in the background.
     *
     * @throws IllegalStateException when the pool does not exist or no slot could be leased
     */
    public void start() {
        synchronized (lifecycle) {
            if (started) {
                throw new IllegalStateException("runner already started");
            }
            started = true;
        }
        JsonNode template = poolTemplate();
        workspaces.forEach(workspace -> take(workspace, template));
        if (held.isEmpty()) {
            throw new IllegalStateException(
                    "no workspace of pool " + config.pool() + " could be registered and leased");
        }
        Duration period = config.heartbeatPeriod();
        synchronized (lifecycle) {
            heartbeats = Executors.newSingleThreadScheduledExecutor(
                    Thread.ofVirtual().name("runner-heartbeat").factory());
            heartbeats.scheduleAtFixedRate(
                    this::heartbeatSafely, period.toMillis(), period.toMillis(), TimeUnit.MILLISECONDS);
        }
        workspaces.stream().filter(held::contains).forEach(this::startInformer);
        log.info("runner.started", "plan", config.plan(), "pool", config.pool(), "workspaces", held.size());
        synchronized (lifecycle) {
            if (stopped) {
                return;
            }
            if (!config.retention().isZero()) {
                // Ends with the provisioning threads, which a shutdown interrupts.
                provisioning.add(Thread.ofVirtual().name("runner-retention").start(this::retentionLoop));
            }
            for (String workspace : workspaces) {
                provisioning.add(Thread.ofVirtual().name("runner-provision").start(() -> reconcileLoop(workspace)));
            }
        }
    }

    private void retentionLoop() {
        try {
            while (true) {
                Retention.prune(config.root(), config.retention(), clock.instant(), log);
                Thread.sleep(RETENTION_PERIOD);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * Blocks until the runner serves no slot and every one was refused {@link #MAX_RETRIES} times in a row. The attempts
     * go on: the caller is expected to stop the runner.
     */
    public void awaitNoSlotLeft() throws InterruptedException {
        noSlotLeft.await();
    }

    /**
     * Registers a slot and takes its lease; a failure is logged.
     *
     * @return whether the slot is now held
     */
    private boolean take(String workspace, JsonNode template) {
        try {
            if (register(workspace, template) && acquireLease(workspace)) {
                // Whatever ran on it while it was not held is over: the next pass looks for it again.
                recovered.remove(workspace);
                held.add(workspace);
                log.info(
                        "workspace.leased",
                        "workspace",
                        workspace,
                        "ttl",
                        config.ttl().toString());
                return true;
            }
            log.warn("workspace.skipped", "workspace", workspace);
        } catch (ApiException e) {
            log.error("workspace.failed", "workspace", workspace, "status", e.status(), "message", e.getMessage());
        } catch (UncheckedIOException e) {
            log.error("workspace.failed", "workspace", workspace, "message", e.getMessage());
        }
        return false;
    }

    /** Watches the tasks bound to a held workspace, until {@link #closeInformer}. */
    private void startInformer(String workspace) {
        synchronized (lifecycle) {
            if (stopped || informers.containsKey(workspace)) {
                return;
            }
        }
        SharedInformer<Resource> informer = new SharedInformer<>(
                api,
                ListOptions.subtreeOf(config.plan(), TASK, null, TASK_WORKSPACE_FIELD + "=" + workspace),
                Function.identity(),
                SharedInformer.Settings.defaults());
        informer.addHandler(new SharedInformer.EventHandler<>() {
            @Override
            public void onAdd(Resource task) {
                log.info("task.bound", "task", task.id(), "workspace", workspace);
                if (TaskRuns.isRunnable(task)) {
                    wakeup(workspace).release();
                }
            }

            @Override
            public void onUpdate(Resource before, Resource task) {
                // On the change only: a task that stays runnable but cannot be claimed is left to the periodic pass.
                if (!TaskRuns.isRunnable(before) && TaskRuns.isRunnable(task)) {
                    wakeup(workspace).release();
                }
            }

            @Override
            public void onDelete(Resource task) {
                log.info("task.unbound", "task", task.id(), "workspace", workspace);
            }
        });
        informer.start();
        synchronized (lifecycle) {
            informers.put(workspace, informer);
        }
    }

    private void closeInformer(String workspace) {
        SharedInformer<Resource> informer;
        synchronized (lifecycle) {
            informer = informers.remove(workspace);
        }
        if (informer != null) {
            informer.close();
        }
    }

    private Semaphore wakeup(String workspace) {
        return wakeups.computeIfAbsent(workspace, id -> new Semaphore(0));
    }

    /** Serves one slot until the runner stops: provisions it and runs its tasks while held, else takes it again. */
    private void reconcileLoop(String workspace) {
        try {
            while (!stopping()) {
                if (!held.contains(workspace)) {
                    takeAgain(workspace);
                    continue;
                }
                boolean again = false;
                try {
                    // This pass sees everything reported so far: only a later event calls for another one.
                    wakeup(workspace).drainPermits();
                    reconcile(workspace);
                    if (taskRuns != null && held.contains(workspace)) {
                        again = runTask(workspace);
                    }
                    // A shutdown during a run does not interrupt this thread: it must not sleep on.
                    if (stopping()) {
                        return;
                    }
                } catch (RuntimeException e) {
                    if (stopping()) {
                        return;
                    }
                    log.warn("provision.error", "workspace", workspace, "message", String.valueOf(e.getMessage()));
                }
                if (!again) {
                    wakeup(workspace).tryAcquire(config.heartbeatPeriod().toNanos(), TimeUnit.NANOSECONDS);
                }
            }
        } catch (InterruptedException e) {
            // shutdown
        }
    }

    /**
     * One attempt to take a slot that is not held, after a delay that doubles with each failure. The first delay also
     * leaves the pool operator the time to create the replacement of a workspace it deleted, which is then adopted.
     */
    private void takeAgain(String workspace) throws InterruptedException {
        closeInformer(workspace);
        int failures = retries.getOrDefault(workspace, 0);
        Duration delay = retryDelay.multipliedBy(1L << Math.min(failures, 16));
        Duration max = retryDelay.compareTo(MAX_RETRY_DELAY) > 0 ? retryDelay : MAX_RETRY_DELAY;
        Thread.sleep(delay.compareTo(max) < 0 ? delay : max);
        if (stopping()) {
            return;
        }
        boolean taken = false;
        try {
            taken = take(workspace, poolTemplate());
        } catch (RuntimeException e) {
            log.error("workspace.failed", "workspace", workspace, "message", String.valueOf(e.getMessage()));
        }
        if (taken) {
            retries.remove(workspace);
            startInformer(workspace);
            return;
        }
        retries.merge(workspace, 1, Integer::sum);
        if (noSlotLeft.getCount() > 0
                && held.isEmpty()
                && workspaces.stream().allMatch(id -> retries.getOrDefault(id, 0) >= MAX_RETRIES)) {
            log.error("runner.noSlot", "pool", config.pool(), "attempts", MAX_RETRIES);
            noSlotLeft.countDown();
        }
    }

    /**
     * Runs at most one task on the workspace, unless the runner is stopping. Meanwhile a shutdown does not interrupt this
     * thread: an interrupted thread sends no request, so the run could not be reported. The run sees the shutdown through
     * {@link #stopping} and cancels itself.
     *
     * @return whether the next pass is due at once: a bound task ran, so the workspace is to be cleaned and others may wait
     */
    private boolean runTask(String workspace) throws InterruptedException {
        synchronized (lifecycle) {
            if (stopped) {
                return false;
            }
            runningTasks.add(Thread.currentThread());
        }
        try {
            JsonNode pool = readPool();
            Path dir = WorkspaceProvisioner.slotPath(config.root(), workspaces.indexOf(workspace) + 1);
            if (MODE_PULL.equals(Json.text(pool.get("mode")))) {
                // No pass at once: a failed run stays ready, and would be claimed again without a pause.
                taskRuns.pullOne(workspace, dir, pool);
                return false;
            }
            return taskRuns.runOne(workspace, dir, pool);
        } finally {
            synchronized (lifecycle) {
                runningTasks.remove(Thread.currentThread());
            }
        }
    }

    private boolean stopping() {
        synchronized (lifecycle) {
            return stopped;
        }
    }

    /**
     * Tells which read-write run uses a workspace, to be called before its usage is released: the work found when cleaning
     * is filed under it. Without this (after a restart) it is looked up among the taskruns of the runner's plan and its
     * sub-plans.
     */
    void recordRun(String workspace, RunRef run) {
        lastRuns.put(workspace, run);
    }

    /**
     * Brings one held workspace to {@code idle}, provisioning its slot when needed: a new or {@code broken} workspace, a
     * change of the pool's repository, sparse paths or submodules, or {@code maxReuses} reached. A {@code cleaning}
     * workspace is cleaned: the work of its run is kept, the slot reset and {@code reuseCount} incremented. One found
     * {@code draining} at start, or drained by a runner shutdown, is cleaned too, without counting a reuse. A workspace
     * in use ({@code busy}, or with a run in {@code usage}) is left alone, as is one drained by someone else while the
     * runner runs. A failed provisioning or cleaning leaves it
     * {@code broken} with a {@code message}; it is tried again when the pool changes or the runner restarts. The first
     * pass of a runner process first kills the processes that a previous one left in the slot, then ends the runs it left
     * on the workspace ({@link #recoverRuns}).
     */
    void reconcile(String workspace) throws InterruptedException {
        synchronized (slotLocks.computeIfAbsent(workspace, id -> new Object())) {
            Resource current = find(WORKSPACE, workspace);
            if (current == null) {
                // Removed without waiting for our finalizer.
                if (held.contains(workspace)) {
                    finalizeWorkspace(workspace, null);
                }
                return;
            }
            if (!recovered.contains(workspace)) {
                // First: nothing may write to the slot once its runs are over and it is cleaned.
                int left = provisioner.killLeftovers(workspaces.indexOf(workspace) + 1);
                if (left > 0) {
                    log.warn("workspace.leftovers.killed", "workspace", workspace, "processes", left);
                }
                recoverRuns(current);
                recovered.add(workspace);
                current = find(WORKSPACE, workspace);
                if (current == null) {
                    return;
                }
            }
            if (current.deletionTime() != null) {
                finalizeWorkspace(workspace, current);
                return;
            }
            reconcileSlot(CleanupFinalizer.add(api, current));
            releaseRunFinalizers(workspace);
        }
    }

    /**
     * Ends the runs that a previous process of this runner left on a workspace. A runner restarted before the health
     * operator saw it gone takes its leases again, so nothing else would end them and the workspace would stay in use.
     * Called before this process runs anything on the workspace: every run found there is orphaned.
     *
     * <p>A {@code pending} or {@code running} taskrun becomes {@code failed} with reason {@code stuck}, and its
     * {@code started} task goes back to {@code unstarted}; then {@code usage} is released, which sets a {@code busy}
     * workspace to {@code cleaning}. The usage goes last, so that a pass that failed in the middle is repeated.
     */
    private void recoverRuns(Resource workspace) {
        String id = workspace.id();
        JsonNode usage =
                Json.mapper().valueToTree(workspace.additionalProperties().get("usage"));
        Set<String> used = new LinkedHashSet<>();
        if (usage != null) {
            String writer = Json.text(usage.get("readWrite"));
            if (writer != null) {
                used.add(writer);
            }
            used.addAll(strings(usage, "readOnly"));
        }
        Set<String> tasks = new HashSet<>();
        for (Resource run : taskruns(id)) {
            boolean active = List.of("pending", "running").contains(phase(run));
            // A run still in usage and already stuck is one an earlier pass failed without finishing.
            boolean interrupted = used.contains(run.id())
                    && "stuck".equals(run.additionalProperties().get("reason"));
            if (!active && !interrupted) {
                continue;
            }
            if (active) {
                ObjectNode patch = Json.mapper().createObjectNode();
                patch.put("phase", "failed");
                patch.put("reason", "stuck");
                patch.put("endTime", clock.instant().toString());
                api.patch(run.plan(), TASKRUN, run.id(), patch, run.version());
                log.warn("taskrun.orphaned", "taskrun", run.id(), "workspace", id);
            }
            if (run.additionalProperties().get("task") instanceof String task) {
                tasks.add(task);
            }
        }
        if (!tasks.isEmpty()) {
            requeue(id, tasks);
        }
        WorkspaceUsage admission = new WorkspaceUsage(api, config.plan());
        used.forEach(run -> admission.release(id, run));
    }

    /**
     * Releases the claim of the {@code started} tasks of orphaned runs and offers them again. A task that another
     * workspace or an agent has taken since is left alone.
     */
    private void requeue(String workspace, Set<String> ids) {
        // Listed, not read by id: a task may be in a sub-plan of the runner's plan.
        ListOptions options = ListOptions.subtreeOf(config.plan(), TASK, null, "status=started");
        List<Resource> started = new ArrayList<>();
        String token = null;
        do {
            ListPage page = api.list(token == null ? options : options.withContinue(token));
            page.items().stream().filter(task -> ids.contains(task.id())).forEach(started::add);
            token = page.continueToken();
        } while (token != null);
        for (Resource task : started) {
            Object bound = task.additionalProperties().get(TASK_WORKSPACE_FIELD);
            if (bound != null && !workspace.equals(bound)) {
                continue;
            }
            try {
                Resource lease = api.get(task.plan(), LEASE, task.id());
                if (!workspace.equals(lease.additionalProperties().get(TASK_WORKSPACE_FIELD))) {
                    continue;
                }
                api.delete(task.plan(), LEASE, task.id(), null);
            } catch (ApiException e) {
                if (e.status() != 404) {
                    throw e;
                }
            }
            // Read again: the task may change as soon as its claim goes.
            Resource current = api.get(task.plan(), TASK, task.id());
            if (!"started".equals(current.additionalProperties().get("status"))) {
                continue;
            }
            ObjectNode patch = Json.mapper().createObjectNode();
            patch.put("status", "unstarted");
            patch.putNull(TASK_WORKSPACE_FIELD);
            api.patch(task.plan(), TASK, task.id(), patch, current.version());
            log.info("task.requeued", "task", task.id(), "workspace", workspace);
        }
    }

    private void reconcileSlot(Resource current) throws InterruptedException {
        String workspace = current.id();
        JsonNode pool = readPool();
        Provisioner.Spec spec = spec(pool.path("template"));
        boolean first = reconciled.add(workspace);
        String phase = phase(current);
        if (!List.of("provisioning", "idle", "cleaning", "broken", "draining").contains(phase)
                || (phase.equals("draining") && !first && !drainedByShutdown(current))
                || inUse(current)) {
            return;
        }
        int slot = workspaces.indexOf(workspace) + 1;
        Object reuses = current.additionalProperties().get("reuseCount");
        boolean worn = pool.has("maxReuses")
                && reuses instanceof Number count
                && count.intValue() >= pool.get("maxReuses").asInt();
        if (phase.equals("broken")) {
            if (spec.equals(failed.get(workspace))) {
                return;
            }
        } else if (provisioner.isCurrent(slot, workspace, spec)) {
            if (phase.equals("cleaning")) {
                clean(current, slot, spec, pool);
                return;
            }
            if (!worn) {
                if (phase.equals("draining")) {
                    // The shutdown may have come before or during a cleaning.
                    reset(current, slot, spec, null);
                } else if (!phase.equals("idle")) {
                    setPhase(current, "idle");
                }
                return;
            }
        }
        provision(current, slot, spec);
    }

    /**
     * Removes the finalizer of the taskruns of the workspace that are over. Called from the thread that runs them, so none
     * is running here. A taskrun that ended without its report (a runner that died) is released at once; a deleted one only
     * once the workspace is clean again.
     */
    private void releaseRunFinalizers(String workspace) {
        List<Resource> runs =
                taskruns(workspace).stream().filter(CleanupFinalizer::isOn).toList();
        for (Resource run : runs) {
            if (run.deletionTime() == null) {
                if (List.of("succeeded", "failed", "canceled").contains(phase(run))) {
                    CleanupFinalizer.remove(api, run.plan(), TASKRUN, run.id());
                }
                continue;
            }
            Resource current = find(WORKSPACE, workspace);
            if (current == null) {
                return;
            }
            if (inUse(current)) {
                // Deleted while nothing executes it: it gives the workspace back, which is then cleaned.
                new WorkspaceUsage(api, config.plan()).release(workspace, run.id());
            } else if (List.of("idle", "draining").contains(phase(current))) {
                CleanupFinalizer.remove(api, run.plan(), TASKRUN, run.id());
                log.info("taskrun.finalized", "taskrun", run.id(), "workspace", workspace);
            }
        }
    }

    /**
     * The cleanup of a deleted workspace: the work found in the slot is kept and the slot removed, then the finalizers of
     * its taskruns and its own are removed and the slot is no longer served. When the work cannot be kept, the slot and the
     * finalizers stay, and the next pass tries again. Needs neither the lease nor the pool, which may both be gone.
     *
     * @param current the workspace being deleted, or null when it is gone already (the pool is then needed)
     */
    private void finalizeWorkspace(String workspace, Resource current) throws InterruptedException {
        int slot = workspaces.indexOf(workspace) + 1;
        Provisioner.Spec spec;
        try {
            spec = spec(readPool().path("template"));
        } catch (IllegalStateException e) {
            if (current == null) {
                throw e;
            }
            spec = spec(Json.mapper().valueToTree(current.additionalProperties()));
        }
        try {
            keepWork(workspace, slot, spec);
            provisioner.remove(slot);
        } catch (Provisioner.ProvisionException e) {
            log.error("workspace.finalize.failed", "workspace", workspace, "message", e.getMessage());
            return;
        }
        for (Resource run : taskruns(workspace)) {
            if (CleanupFinalizer.isOn(run)) {
                CleanupFinalizer.remove(api, run.plan(), TASKRUN, run.id());
            }
        }
        if (current != null) {
            CleanupFinalizer.remove(api, config.plan(), WORKSPACE, workspace);
        }
        forget(workspace);
        log.info("workspace.finalized", "workspace", workspace);
    }

    /** Stops serving a deleted workspace (its slot is then taken again) and drops its lease, when it is still there. */
    private void forget(String workspace) {
        closeInformer(workspace);
        synchronized (leases) {
            held.remove(workspace);
            try {
                api.delete(config.plan(), LEASE, workspace, null);
            } catch (ApiException e) {
                if (e.status() != 404) {
                    log.error("lease.release.failed", "workspace", workspace, "status", e.status());
                }
            }
        }
        lastRuns.remove(workspace);
        failed.remove(workspace);
        reconciled.remove(workspace);
        recovered.remove(workspace);
    }

    /** Cleans after a run; a workspace that reached {@code maxReuses} is reprovisioned instead. */
    private void clean(Resource current, int slot, Provisioner.Spec spec, JsonNode pool) throws InterruptedException {
        Object reuses = current.additionalProperties().get("reuseCount");
        int count = (reuses instanceof Number number ? number.intValue() : 0) + 1;
        if (pool.has("maxReuses") && count >= pool.get("maxReuses").asInt()) {
            // Straight to provisioning, which keeps the work too, so that no run is admitted in between.
            provision(current, slot, spec);
            return;
        }
        reset(current, slot, spec, count);
    }

    /**
     * Keeps the work of the slot and resets it, then sets the workspace {@code idle}; {@code broken} when the tree cannot
     * be restored.
     *
     * @param reuseCount the new {@code reuseCount}, or null to leave it
     */
    private void reset(Resource current, int slot, Provisioner.Spec spec, Integer reuseCount)
            throws InterruptedException {
        String workspace = current.id();
        String from = phase(current);
        try {
            keepWork(workspace, slot, spec);
            provisioner.clean(slot, spec);
        } catch (Provisioner.ProvisionException e) {
            // Not reprovisioned at once: that would delete whatever could not be kept.
            failed.put(workspace, spec);
            log.error("workspace.broken", "workspace", workspace, "message", e.getMessage());
            finish(workspace, from, "broken", e.getMessage(), null);
            return;
        }
        lastRuns.remove(workspace);
        finish(workspace, from, "idle", null, reuseCount);
        log.info("workspace.cleaned", "workspace", workspace);
    }

    /**
     * Saves the changes found in a slot: a branch {@code taskplan/<task-id>} when the pool has a push remote, else a diff
     * {@code artifact} of the run. A diff that the server does not take stays in a file under the runner's root.
     */
    private void keepWork(String workspace, int slot, Provisioner.Spec spec)
            throws Provisioner.ProvisionException, InterruptedException {
        RunRef run = lastRuns.containsKey(workspace) ? lastRuns.get(workspace) : findLastRun(workspace);
        String branch = null;
        String fallback = null;
        if (run != null && run.task() != null) {
            // git forbids ':' in a branch name.
            branch = "taskplan/" + run.task().replace(':', '-');
            fallback = branch + "-run-" + run.id().replace(':', '-');
        }
        Optional<Provisioner.Work> kept = provisioner.keep(slot, spec, branch, fallback);
        if (kept.isEmpty()) {
            return;
        }
        Provisioner.Work work = kept.get();
        if (work.branch() != null) {
            log.info("work.pushed", "workspace", workspace, "branch", work.branch());
            addOutputRef(run, "branch", work.branch());
        }
        if (work.diff() != null) {
            storeDiff(workspace, run, work.diff());
        }
    }

    private void storeDiff(String workspace, RunRef run, Path diff) {
        try {
            if (run == null || Files.size(diff) > MAX_ARTIFACT) {
                log.warn("work.kept.locally", "workspace", workspace, "file", diff.toString());
                return;
            }
            byte[] content = Files.readAllBytes(diff);
            ObjectNode body = Json.mapper().createObjectNode();
            body.put("taskrun", run.id());
            if (run.task() != null) {
                body.put("task", run.task());
            }
            body.put("kind", "diff");
            body.put("contentType", "text/x-diff");
            if (content.length > MAX_INLINE_ARTIFACT) {
                body.put("contentRef", api.upload(run.plan(), content));
            } else {
                try {
                    body.put(
                            "content",
                            StandardCharsets.UTF_8
                                    .newDecoder()
                                    .decode(ByteBuffer.wrap(content))
                                    .toString());
                } catch (CharacterCodingException notText) {
                    body.put("content", Base64.getEncoder().encodeToString(content));
                    body.put("contentEncoding", "base64");
                }
            }
            body.putArray("ownerReferences").addObject().put("type", TASKRUN).put("id", run.id());
            String artifact = api.create(run.plan(), ARTIFACT, body).id();
            Files.delete(diff);
            log.info("work.stored", "workspace", workspace, "artifact", artifact);
            addOutputRef(run, "artifact", artifact);
            setOutputRef(run, artifact);
        } catch (IOException | ApiException | UnsupportedOperationException e) {
            log.warn("work.kept.locally", "workspace", workspace, "file", diff.toString(), "message", e.getMessage());
        }
    }

    /** Lists the kept work on the task, for its dependants and reviewers. */
    private void addOutputRef(RunRef run, String kind, String ref) {
        if (run == null || run.task() == null) {
            return;
        }
        try {
            Resource task = api.get(run.plan(), TASK, run.task());
            Object refs = task.additionalProperties().get("outputRefs");
            ArrayNode updated = refs == null
                    ? Json.mapper().createArrayNode()
                    : (ArrayNode) Json.mapper().<JsonNode>valueToTree(refs);
            updated.addObject().put("kind", kind).put("ref", ref);
            ObjectNode patch = Json.mapper().createObjectNode();
            patch.set("outputRefs", updated);
            // The task may be in an ancestor of the run's plan: it is written in its own.
            api.patch(task.plan(), TASK, task.id(), patch, task.version());
        } catch (ApiException e) {
            log.warn("outputRef.failed", "task", run.task(), "ref", ref, "message", e.getMessage());
        }
    }

    private void setOutputRef(RunRef run, String artifact) {
        try {
            Resource taskrun = api.get(run.plan(), TASKRUN, run.id());
            if (taskrun.additionalProperties().get("outputRef") == null) {
                ObjectNode patch = Json.mapper().createObjectNode();
                patch.put("outputRef", artifact);
                api.patch(taskrun.plan(), TASKRUN, run.id(), patch, taskrun.version());
            }
        } catch (ApiException e) {
            log.warn("outputRef.failed", "taskrun", run.id(), "ref", artifact, "message", e.getMessage());
        }
    }

    /** The taskruns of the workspace, in the runner's plan and its sub-plans. */
    private List<Resource> taskruns(String workspace) {
        ListOptions options = ListOptions.subtreeOf(config.plan(), TASKRUN, null, "workspace=" + workspace);
        List<Resource> runs = new ArrayList<>();
        String token = null;
        do {
            ListPage page = api.list(token == null ? options : options.withContinue(token));
            runs.addAll(page.items());
            token = page.continueToken();
        } while (token != null);
        return runs;
    }

    /** The latest read-write run of the workspace, in the runner's plan and its sub-plans, or null. */
    private RunRef findLastRun(String workspace) {
        Comparator<Resource> byAge =
                Comparator.comparing(Resource::createdTime, Comparator.nullsFirst(Comparator.naturalOrder()));
        return taskruns(workspace).stream()
                .filter(run -> "readWrite".equals(run.additionalProperties().get("access")))
                .max(byAge.thenComparing(Resource::version))
                .map(run -> new RunRef(run.plan(), run.id(), (String)
                        run.additionalProperties().get("task")))
                .orElse(null);
    }

    private void provision(Resource current, int slot, Provisioner.Spec spec) throws InterruptedException {
        String workspace = current.id();
        ObjectNode patch = Json.mapper().createObjectNode();
        patch.put("phase", "provisioning");
        patch.putNull(DRAIN_REASON);
        patch.put("path", WorkspaceProvisioner.slotPath(config.root(), slot).toString());
        patch.put("repository", spec.repository());
        patch.put("baseRef", spec.baseRef());
        if (spec.submodules() == null) {
            patch.putNull("submodules");
        } else {
            patch.set("submodules", spec.submodules());
        }
        if (spec.sparsePaths().isEmpty()) {
            patch.putNull("sparsePaths");
        } else {
            spec.sparsePaths().forEach(patch.putArray("sparsePaths")::add);
        }
        patch.put("reuseCount", 0);
        patch.putNull("message");
        try {
            // If-Match: a run admitted since the read wins, and the next pass looks again.
            api.patch(config.plan(), WORKSPACE, workspace, patch, current.version());
        } catch (ApiException e) {
            if (e.status() == 409) {
                return;
            }
            throw e;
        }
        log.info("workspace.provisioning", "workspace", workspace, "slot", slot);
        try {
            // Whatever the slot holds is about to be deleted.
            keepWork(workspace, slot, spec);
        } catch (Provisioner.ProvisionException e) {
            log.warn("work.lost", "workspace", workspace, "message", e.getMessage());
        }
        lastRuns.remove(workspace);
        try {
            provisioner.provision(slot, workspace, spec);
        } catch (Provisioner.ProvisionException e) {
            failed.put(workspace, spec);
            log.error("workspace.broken", "workspace", workspace, "message", e.getMessage());
            finish(workspace, "provisioning", "broken", e.getMessage(), null);
            return;
        }
        failed.remove(workspace);
        finish(workspace, "provisioning", "idle", null, null);
        log.info("workspace.provisioned", "workspace", workspace);
    }

    /** Sets the outcome, unless someone else moved the workspace out of {@code from} in the meantime. */
    private void finish(String workspace, String from, String phase, String message, Integer reuseCount) {
        for (int attempt = 0; attempt < WorkspaceUsage.MAX_ATTEMPTS; attempt++) {
            Resource current = find(WORKSPACE, workspace);
            if (current == null || !from.equals(phase(current))) {
                return;
            }
            ObjectNode patch = Json.mapper().createObjectNode();
            patch.put("phase", phase);
            patch.putNull(DRAIN_REASON);
            patch.put("message", message);
            if (reuseCount != null) {
                patch.put("reuseCount", reuseCount.intValue());
            }
            try {
                api.patch(config.plan(), WORKSPACE, workspace, patch, current.version());
                return;
            } catch (ApiException e) {
                if (e.status() != 409) {
                    throw e;
                }
            }
        }
    }

    private void setPhase(Resource current, String phase) {
        ObjectNode patch = Json.mapper().createObjectNode();
        patch.put("phase", phase);
        try {
            api.patch(config.plan(), WORKSPACE, current.id(), patch, current.version());
            log.info("workspace." + phase, "workspace", current.id());
        } catch (ApiException e) {
            if (e.status() != 409) {
                throw e;
            }
            // Changed since it was read: the next pass decides again, as if this one had not happened.
            reconciled.remove(current.id());
        }
    }

    private static String phase(Resource workspace) {
        return String.valueOf(workspace.additionalProperties().get("phase"));
    }

    private static boolean inUse(Resource workspace) {
        JsonNode usage =
                Json.mapper().valueToTree(workspace.additionalProperties().get("usage"));
        return usage != null
                && (Json.text(usage.get("readWrite")) != null
                        || !usage.path("readOnly").isEmpty());
    }

    /**
     * One heartbeat: renews the lease of every held workspace and mirrors {@code lastHeartbeatTime} on the workspace. A
     * workspace whose lease another principal now holds is dropped from the held set: its run is canceled, and its slot is
     * taken again once the lease is free.
     */
    public void heartbeat() {
        for (String workspace : List.copyOf(held)) {
            try {
                synchronized (leases) {
                    if (!held.contains(workspace)) {
                        continue;
                    }
                    if (!renewLease(workspace)) {
                        held.remove(workspace);
                        log.error("lease.lost", "workspace", workspace);
                        continue;
                    }
                }
                ObjectNode patch = Json.mapper().createObjectNode();
                patch.put("lastHeartbeatTime", clock.instant().toString());
                api.patch(config.plan(), WORKSPACE, workspace, patch, null);
            } catch (ApiException e) {
                log.warn("heartbeat.failed", "workspace", workspace, "status", e.status(), "message", e.getMessage());
            } catch (UncheckedIOException e) {
                log.warn("heartbeat.failed", "workspace", workspace, "message", e.getMessage());
            }
        }
    }

    private void heartbeatSafely() {
        try {
            heartbeat();
        } catch (RuntimeException e) {
            log.error("heartbeat.error", "message", String.valueOf(e.getMessage()));
        }
    }

    /**
     * Graceful shutdown: cancels and reports the runs in progress, stops the heartbeat and the informers, sets every held
     * workspace to {@code draining}, unbinds the tasks that have not started on it, then releases its lease. Safe to call
     * more than once.
     */
    public void shutdown() {
        ScheduledExecutorService scheduler;
        synchronized (lifecycle) {
            if (stopped) {
                return;
            }
            stopped = true;
            scheduler = heartbeats;
        }
        log.info("runner.stopping", "workspaces", held.size());
        stopProvisioning();
        if (scheduler != null) {
            scheduler.shutdownNow();
            try {
                scheduler.awaitTermination(5, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        List<SharedInformer<Resource>> stoppedInformers;
        synchronized (lifecycle) {
            stoppedInformers = List.copyOf(informers.values());
        }
        stoppedInformers.forEach(SharedInformer::close);
        // A run in progress was canceled and reported by its reconcile thread, which the provisioning stop above waited
        // for.
        for (String workspace : List.copyOf(held)) {
            // While the lease is live: the health operator takes a drained workspace with tasks and no lease as lost.
            if (drain(workspace)) {
                unbindQueued(workspace);
            }
        }
        for (String workspace : List.copyOf(held)) {
            release(workspace);
        }
        held.clear();
        try {
            provisioner.close();
        } catch (Exception e) {
            log.warn("provisioner.close.failed", "message", String.valueOf(e.getMessage()));
        }
        log.info("runner.stopped");
    }

    /**
     * Interrupts the provisioning, which kills its commands, and waits for it and for the runs in progress before the
     * workspaces are drained. A thread running a task is interrupted only when it does not end in time.
     */
    private void stopProvisioning() {
        List<Thread> threads;
        synchronized (lifecycle) {
            threads = List.copyOf(provisioning);
            threads.stream().filter(thread -> !runningTasks.contains(thread)).forEach(Thread::interrupt);
        }
        try {
            for (Thread thread : threads) {
                if (!thread.join(Duration.ofSeconds(30))) {
                    thread.interrupt();
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private JsonNode poolTemplate() {
        JsonNode template = readPool().get("template");
        if (template == null) {
            throw new IllegalStateException("workspace-pool " + config.pool() + " has no template");
        }
        return template;
    }

    private JsonNode readPool() {
        Resource pool;
        try {
            pool = api.get(config.plan(), WORKSPACE_POOL, config.pool());
        } catch (ApiException e) {
            throw new IllegalStateException(
                    "workspace-pool " + config.pool() + " not readable in plan " + config.plan() + ": "
                            + e.getMessage(),
                    e);
        }
        return Json.mapper().valueToTree(pool.additionalProperties());
    }

    private static Provisioner.Spec spec(JsonNode template) {
        return new Provisioner.Spec(
                requiredText(template, "repository"),
                requiredText(template, "baseRef"),
                template.get("submodules"),
                strings(template, "sparsePaths"),
                strings(template, "setupCommands"),
                strings(template, "cachePaths"),
                Json.text(template.get("pushRemote")));
    }

    private static List<String> strings(JsonNode template, String field) {
        List<String> out = new ArrayList<>();
        template.path(field).forEach(n -> out.add(n.asString()));
        return out;
    }

    /**
     * Makes sure the workspace exists for this host. An existing one is adopted when its host is this host, and left as it is.
     *
     * @return false when the workspace belongs to another host
     */
    private boolean register(String workspace, JsonNode template) {
        Resource existing = find(WORKSPACE, workspace);
        if (existing != null) {
            Object host = existing.additionalProperties().get("host");
            if (!config.host().equals(host)) {
                log.error("workspace.foreign", "workspace", workspace, "host", String.valueOf(host));
                return false;
            }
            log.info("workspace.adopted", "workspace", workspace);
            return true;
        }
        ObjectNode body = Json.mapper().createObjectNode();
        body.put("id", workspace);
        body.put("host", config.host());
        body.put(
                "path",
                WorkspaceProvisioner.slotPath(config.root(), workspaces.indexOf(workspace) + 1)
                        .toString());
        body.put("repository", requiredText(template, "repository"));
        body.put("baseRef", requiredText(template, "baseRef"));
        if (template.has("submodules")) {
            body.set("submodules", template.get("submodules"));
        }
        if (template.has("sparsePaths")) {
            body.set("sparsePaths", template.get("sparsePaths"));
        }
        body.set("executors", executors(template));
        body.set("labels", Json.mapper().valueToTree(labels(template)));
        body.put("phase", "provisioning");
        body.putArray("finalizers").add(CleanupFinalizer.NAME);
        body.put("lastHeartbeatTime", clock.instant().toString());
        api.create(config.plan(), WORKSPACE, body);
        log.info(
                "workspace.registered",
                "workspace",
                workspace,
                "path",
                body.get("path").asString());
        return true;
    }

    /**
     * Takes the lease of a workspace. When the lease exists (a restart of this runner, or another holder), it is renewed
     * instead: the renewal succeeds only when this principal holds it.
     *
     * @return false when another principal holds the lease
     */
    private boolean acquireLease(String workspace) {
        return createLease(workspace) || renewLease(workspace);
    }

    /** Creates the lease; false when it already exists (409). */
    private boolean createLease(String workspace) {
        ObjectNode body = Json.mapper().createObjectNode();
        body.put("id", workspace);
        body.put("resourceType", WORKSPACE);
        body.put("ttl", config.ttl().toString());
        try {
            api.create(config.plan(), LEASE, body);
            return true;
        } catch (ApiException e) {
            if (e.status() == 409) {
                return false;
            }
            throw e;
        }
    }

    /**
     * Extends the lease of a workspace. An expired lease (404) is taken again; a lease held by another principal (409) is
     * lost.
     *
     * @return false when the lease is now held by someone else
     */
    private boolean renewLease(String workspace) {
        ObjectNode patch = Json.mapper().createObjectNode();
        patch.put("ttl", config.ttl().toString());
        try {
            api.patch(config.plan(), LEASE, workspace, patch, null);
            return true;
        } catch (ApiException e) {
            if (e.status() == 404) {
                log.warn("lease.expired", "workspace", workspace);
                return createLease(workspace);
            }
            if (e.status() == 409) {
                return false;
            }
            throw e;
        }
    }

    /**
     * Offers again the tasks bound to a drained workspace that have not started: nothing runs them until the runner is
     * back, and left bound they make the health operator mark the workspace broken. A failure is logged.
     */
    private void unbindQueued(String workspace) {
        ListOptions options = ListOptions.subtreeOf(config.plan(), TASK, null, TASK_WORKSPACE_FIELD + "=" + workspace);
        try {
            String token = null;
            do {
                ListPage page = api.list(token == null ? options : options.withContinue(token));
                for (Resource task : page.items()) {
                    Object status = task.additionalProperties().get("status");
                    if (status == null || "backlog".equals(status) || "unstarted".equals(status)) {
                        unbind(task, workspace);
                    }
                }
                token = page.continueToken();
            } while (token != null);
        } catch (ApiException e) {
            log.warn("task.unbind.failed", "workspace", workspace, "status", e.status(), "message", e.getMessage());
        } catch (UncheckedIOException e) {
            log.warn("task.unbind.failed", "workspace", workspace, "message", e.getMessage());
        }
    }

    private void unbind(Resource task, String workspace) {
        ObjectNode patch = Json.mapper().createObjectNode();
        patch.putNull(TASK_WORKSPACE_FIELD);
        try {
            api.patch(task.plan(), TASK, task.id(), patch, task.version());
            log.info("task.requeued", "task", task.id(), "workspace", workspace);
        } catch (ApiException e) {
            log.warn("task.unbind.failed", "task", task.id(), "status", e.status(), "message", e.getMessage());
        } catch (UncheckedIOException e) {
            log.warn("task.unbind.failed", "task", task.id(), "message", e.getMessage());
        }
    }

    /** Sets the workspace {@code draining}; false when it is left as it is. */
    private boolean drain(String workspace) {
        for (int attempt = 1; ; attempt++) {
            Long version = null;
            try {
                Resource current = find(WORKSPACE, workspace);
                if (current != null) {
                    // A broken workspace takes no task anyway, and stays to be reprovisioned. One already drained by
                    // someone else is left for the pool to delete.
                    if ("broken".equals(phase(current))
                            || ("draining".equals(phase(current)) && !drainedByShutdown(current))) {
                        return false;
                    }
                    version = current.version();
                }
            } catch (ApiException e) {
                log.warn("workspace.read.failed", "workspace", workspace, "status", e.status());
            } catch (UncheckedIOException e) {
                log.warn("workspace.read.failed", "workspace", workspace, "message", e.getMessage());
            }
            ObjectNode patch = Json.mapper().createObjectNode();
            patch.put("phase", "draining");
            patch.put(DRAIN_REASON, RUNNER_SHUTDOWN);
            try {
                api.patch(config.plan(), WORKSPACE, workspace, patch, version);
                log.info("workspace.draining", "workspace", workspace);
                return true;
            } catch (ApiException e) {
                if (e.status() != 409 || attempt >= WorkspaceUsage.MAX_ATTEMPTS) {
                    log.error(
                            "workspace.drain.failed",
                            "workspace",
                            workspace,
                            "status",
                            e.status(),
                            "message",
                            e.getMessage());
                    return false;
                }
            } catch (UncheckedIOException e) {
                log.error("workspace.drain.failed", "workspace", workspace, "message", e.getMessage());
                return false;
            }
        }
    }

    private static boolean drainedByShutdown(Resource workspace) {
        return RUNNER_SHUTDOWN.equals(workspace.additionalProperties().get(DRAIN_REASON));
    }

    private void release(String workspace) {
        try {
            api.delete(config.plan(), LEASE, workspace, null);
            log.info("lease.released", "workspace", workspace);
        } catch (ApiException e) {
            log.error("lease.release.failed", "workspace", workspace, "status", e.status(), "message", e.getMessage());
        } catch (UncheckedIOException e) {
            log.error("lease.release.failed", "workspace", workspace, "message", e.getMessage());
        }
    }

    /** The resource, or null when absent. */
    private Resource find(String type, String id) {
        try {
            return api.get(config.plan(), type, id);
        } catch (ApiException e) {
            if (e.status() == 404) {
                return null;
            }
            throw e;
        }
    }

    /**
     * The executors the pool asks for, without {@code container} when this host has no container engine (the runner
     * advertises only what it can run). The default is {@code shell}.
     */
    private ArrayNode executors(JsonNode template) {
        ArrayNode out = Json.mapper().createArrayNode();
        if (!template.has("executors")) {
            out.add("shell");
            return out;
        }
        boolean engine = ContainerExecutor.detectEngine().isPresent();
        for (JsonNode executor : template.get("executors")) {
            if (!"container".equals(executor.asString()) || engine) {
                out.add(executor);
            } else {
                log.warn("executor.unavailable", "executor", "container");
            }
        }
        return out;
    }

    /** Pool labels, then the runner's own (pool, os, arch), then the labels given on the command line. */
    private Map<String, String> labels(JsonNode template) {
        Map<String, String> out = new LinkedHashMap<>();
        if (template.has("labels")) {
            template.get("labels")
                    .properties()
                    .forEach(e -> out.put(e.getKey(), e.getValue().asString()));
        }
        out.put("pool", config.pool());
        out.put("os", osName());
        out.put("arch", System.getProperty("os.arch").toLowerCase(Locale.ROOT));
        out.putAll(config.labels());
        return out;
    }

    private static String osName() {
        String os = System.getProperty("os.name").toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]+", "-");
        return os.replaceAll("^-+|-+$", "");
    }

    private static String requiredText(JsonNode template, String field) {
        JsonNode value = template.get(field);
        if (value == null || value.asString().isBlank()) {
            throw new IllegalStateException("workspace-pool template has no " + field);
        }
        return value.asString();
    }
}
