package org.taskplan.cli.runner;

import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import org.taskplan.client.Json;
import org.taskplan.client.api.ApiClient;
import org.taskplan.client.api.ApiClient.ListOptions;
import org.taskplan.client.api.ApiException;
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
 *   <li>provision each slot and keep it provisioned ({@link #reconcile}): at start, then every TTL/3;
 *   <li>run one informer per slot on the tasks bound to that workspace ({@code fieldSelector=workspace=<id>}). The
 *       informer only logs bindings: running the bound tasks (with {@link ShellExecutor} or {@link PromptExecutor}) is taskplan-98b.12.
 * </ol>
 *
 * <p>{@link #shutdown} (also run from the JVM shutdown hook) stops provisioning, the heartbeat and the informers, sets each
 * workspace that is not {@code broken} to {@code draining} and then releases its lease. A runner killed without a shutdown lets its leases expire; the workspace
 * health operator then marks the workspaces broken.
 *
 * <p>Thread model: one scheduled thread for heartbeats, one virtual thread per informer and one per slot for provisioning,
 * so that a long provisioning does not delay the heartbeats. Log lines are written to stderr through {@link RunnerLog}.
 */
public final class Runner {

    /** The resource type of a workspace. */
    static final String WORKSPACE = "workspace";

    /** The resource type of a lease. */
    static final String LEASE = "lease";

    /** The resource type of a task. */
    static final String TASK = "task";

    /** The resource type of a workspace pool. */
    static final String WORKSPACE_POOL = "workspace-pool";

    /** The field of a task naming its bound workspace. */
    static final String TASK_WORKSPACE_FIELD = "workspace";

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
     */
    public record Config(
            String plan, String pool, int slots, Path root, String host, Map<String, String> labels, Duration ttl) {

        public Config {
            Objects.requireNonNull(plan, "plan");
            Objects.requireNonNull(pool, "pool");
            Objects.requireNonNull(root, "root");
            Objects.requireNonNull(host, "host");
            Objects.requireNonNull(ttl, "ttl");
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
    private final Provisioner provisioner;
    private final Map<String, Object> slotLocks = new ConcurrentHashMap<>();
    /** The spec whose provisioning failed, by workspace: it is not tried again until the pool changes. */
    private final Map<String, Provisioner.Spec> failed = new ConcurrentHashMap<>();
    /** The workspaces seen once: a draining one is reactivated only when the runner starts. */
    private final Set<String> reconciled = ConcurrentHashMap.newKeySet();

    private final List<Thread> provisioning = new ArrayList<>(); // guarded by lifecycle
    private final List<String> workspaces = new ArrayList<>();
    private final Set<String> held = ConcurrentHashMap.newKeySet();
    private final Map<String, SharedInformer<Resource>> informers = new LinkedHashMap<>();
    private ScheduledExecutorService heartbeats; // guarded by lifecycle
    private boolean started; // guarded by lifecycle
    private boolean stopped; // guarded by lifecycle

    public Runner(ApiClient api, Config config, RunnerLog log, Clock clock) {
        this(api, config, log, clock, new WorkspaceProvisioner(config.root()));
    }

    Runner(ApiClient api, Config config, RunnerLog log, Clock clock, Provisioner provisioner) {
        this.provisioner = Objects.requireNonNull(provisioner, "provisioner");
        this.api = Objects.requireNonNull(api, "api");
        this.config = Objects.requireNonNull(config, "config");
        this.log = Objects.requireNonNull(log, "log");
        this.clock = Objects.requireNonNull(clock, "clock");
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
        for (String workspace : workspaces) {
            try {
                if (register(workspace, template) && acquireLease(workspace)) {
                    held.add(workspace);
                    log.info(
                            "workspace.leased",
                            "workspace",
                            workspace,
                            "ttl",
                            config.ttl().toString());
                } else {
                    log.warn("workspace.skipped", "workspace", workspace);
                }
            } catch (ApiException e) {
                log.error("workspace.failed", "workspace", workspace, "status", e.status(), "message", e.getMessage());
            }
        }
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
        for (String workspace : workspaces) {
            if (!held.contains(workspace)) {
                continue;
            }
            SharedInformer<Resource> informer = new SharedInformer<>(
                    api,
                    new ListOptions(config.plan(), TASK, true, null, TASK_WORKSPACE_FIELD + "=" + workspace, 0, null),
                    Function.identity(),
                    SharedInformer.Settings.defaults());
            informer.addHandler(new SharedInformer.EventHandler<>() {
                @Override
                public void onAdd(Resource task) {
                    log.info("task.bound", "task", task.id(), "workspace", workspace);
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
        log.info("runner.started", "plan", config.plan(), "pool", config.pool(), "workspaces", held.size());
        synchronized (lifecycle) {
            for (String workspace : workspaces) {
                if (held.contains(workspace) && !stopped) {
                    provisioning.add(Thread.ofVirtual().name("runner-provision").start(() -> reconcileLoop(workspace)));
                }
            }
        }
    }

    private void reconcileLoop(String workspace) {
        try {
            while (!stopping() && held.contains(workspace)) {
                try {
                    reconcile(workspace);
                } catch (RuntimeException e) {
                    if (stopping()) {
                        return;
                    }
                    log.warn("provision.error", "workspace", workspace, "message", String.valueOf(e.getMessage()));
                }
                Thread.sleep(config.heartbeatPeriod());
            }
        } catch (InterruptedException e) {
            // shutdown
        }
    }

    private boolean stopping() {
        synchronized (lifecycle) {
            return stopped;
        }
    }

    /**
     * Brings one held workspace to {@code idle}, provisioning its slot when needed: a new or {@code broken} workspace, a
     * change of the pool's repository, sparse paths or submodules, or {@code maxReuses} reached. A workspace in use
     * ({@code busy}, {@code cleaning}, or with a run in {@code usage}) is left alone, as is one drained while the runner
     * runs. A failed provisioning leaves it {@code broken} with a {@code message}; it is tried again when the pool changes or
     * the runner restarts.
     */
    void reconcile(String workspace) throws InterruptedException {
        synchronized (slotLocks.computeIfAbsent(workspace, id -> new Object())) {
            JsonNode pool = readPool();
            Provisioner.Spec spec = spec(pool.path("template"));
            Resource current = find(WORKSPACE, workspace);
            if (current == null) {
                return;
            }
            boolean first = reconciled.add(workspace);
            String phase = phase(current);
            if (!List.of("provisioning", "idle", "broken", "draining").contains(phase)
                    || (phase.equals("draining") && !first)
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
            } else if (!worn && provisioner.isCurrent(slot, workspace, spec)) {
                if (!phase.equals("idle")) {
                    setPhase(current, "idle");
                }
                return;
            }
            provision(current, slot, spec);
        }
    }

    private void provision(Resource current, int slot, Provisioner.Spec spec) throws InterruptedException {
        String workspace = current.id();
        ObjectNode patch = Json.mapper().createObjectNode();
        patch.put("phase", "provisioning");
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
            provisioner.provision(slot, workspace, spec);
        } catch (Provisioner.ProvisionException e) {
            failed.put(workspace, spec);
            log.error("workspace.broken", "workspace", workspace, "message", e.getMessage());
            finishProvisioning(workspace, "broken", e.getMessage());
            return;
        }
        failed.remove(workspace);
        finishProvisioning(workspace, "idle", null);
        log.info("workspace.provisioned", "workspace", workspace);
    }

    /** Sets the outcome, unless someone else moved the workspace out of {@code provisioning} in the meantime. */
    private void finishProvisioning(String workspace, String phase, String message) {
        for (int attempt = 0; attempt < WorkspaceUsage.MAX_ATTEMPTS; attempt++) {
            Resource current = find(WORKSPACE, workspace);
            if (current == null || !"provisioning".equals(phase(current))) {
                return;
            }
            ObjectNode patch = Json.mapper().createObjectNode();
            patch.put("phase", phase);
            patch.put("message", message);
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
     * workspace whose lease another principal now holds is dropped from the held set.
     */
    public void heartbeat() {
        for (String workspace : List.copyOf(held)) {
            try {
                if (!renewLease(workspace)) {
                    held.remove(workspace);
                    log.error("lease.lost", "workspace", workspace);
                    continue;
                }
                ObjectNode patch = Json.mapper().createObjectNode();
                patch.put("lastHeartbeatTime", clock.instant().toString());
                api.patch(config.plan(), WORKSPACE, workspace, patch, null);
            } catch (ApiException e) {
                log.warn("heartbeat.failed", "workspace", workspace, "status", e.status(), "message", e.getMessage());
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
     * Graceful shutdown: stops the heartbeat and the informers, sets every held workspace to {@code draining}, then releases
     * its lease. Safe to call more than once.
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
        // No run executes yet, so nothing is left to finish before the workspaces are drained.
        for (String workspace : List.copyOf(held)) {
            drain(workspace);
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

    /** Interrupts the provisioning, which kills its commands, and waits for it before the workspaces are drained. */
    private void stopProvisioning() {
        List<Thread> threads;
        synchronized (lifecycle) {
            threads = List.copyOf(provisioning);
        }
        threads.forEach(Thread::interrupt);
        try {
            for (Thread thread : threads) {
                thread.join(Duration.ofSeconds(30));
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
                strings(template, "setupCommands"));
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

    private void drain(String workspace) {
        try {
            Resource current = find(WORKSPACE, workspace);
            // A broken workspace takes no task anyway, and stays to be reprovisioned.
            if (current != null && "broken".equals(phase(current))) {
                return;
            }
        } catch (ApiException e) {
            log.warn("workspace.read.failed", "workspace", workspace, "status", e.status());
        }
        ObjectNode patch = Json.mapper().createObjectNode();
        patch.put("phase", "draining");
        try {
            api.patch(config.plan(), WORKSPACE, workspace, patch, null);
            log.info("workspace.draining", "workspace", workspace);
        } catch (ApiException e) {
            log.error(
                    "workspace.drain.failed", "workspace", workspace, "status", e.status(), "message", e.getMessage());
        }
    }

    private void release(String workspace) {
        try {
            api.delete(config.plan(), LEASE, workspace, null);
            log.info("lease.released", "workspace", workspace);
        } catch (ApiException e) {
            log.error("lease.release.failed", "workspace", workspace, "status", e.status(), "message", e.getMessage());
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

    private ArrayNode executors(JsonNode template) {
        if (template.has("executors")) {
            return (ArrayNode) template.get("executors");
        }
        ArrayNode shell = Json.mapper().createArrayNode();
        shell.add("shell");
        return shell;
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
