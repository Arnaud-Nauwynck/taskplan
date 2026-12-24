package org.taskplan.server.operators.pool;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.taskplan.server.core.ApiException;
import org.taskplan.server.core.ApiExceptions.NotFoundException;
import org.taskplan.server.core.ApiExceptions.VersionConflictException;
import org.taskplan.server.core.ListResult;
import org.taskplan.server.core.PlanPath;
import org.taskplan.server.core.Resource;
import org.taskplan.server.core.ResourceKey;
import org.taskplan.server.operators.client.ApiClient;
import org.taskplan.server.operators.client.ApiClient.ListOptions;
import org.taskplan.server.operators.reconcile.LeaderElection;
import org.taskplan.server.operators.scheduler.SchedulerRules;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * The built-in pool operator (PRD.md, Built-in type: workspace-pool, Pool operator): keeps the workspaces of each
 * {@code workspace-pool} between {@code min} and {@code max}, scaled to the idle ones and to the pending demand, and replaces
 * the workspaces that are out of date. Each cycle reads a snapshot of pools, workspaces and tasks, then, per pool:
 *
 * <ul>
 *   <li>a workspace is <em>current</em> when its label {@link #TEMPLATE_LABEL} is the hash of the pool template and its
 *       {@code reuseCount} is below {@code maxReuses}; any other workspace of the pool is <em>stale</em>;
 *   <li>a {@code draining} workspace that is not in use and has no open task bound to it is deleted, with its lease, unless
 *       its runner drained it when shutting down ({@code drainReason: runnerShutdown}): that one is kept, warm checkout
 *       included, for the restarted runner to reactivate. When no runner has held a lease on it for
 *       {@code shutdownGracePeriod} (default {@link #DEFAULT_SHUTDOWN_GRACE}), it is deleted too;
 *   <li>a {@code broken} workspace that is not in use and has no open task bound to it is deleted, with its lease, once no
 *       runner has held a lease on it for {@code shutdownGracePeriod}; while its runner holds one, it is left for that
 *       runner to reprovision;
 *   <li>rolling update: while no workspace is unavailable (draining, provisioning or broken), one idle, free, stale one is
 *       set {@code draining}, so at most one workspace is unavailable at a time. Below {@code max}, one replacement is created
 *       before each drain, so that the pool keeps the size it had when the update started and exceeds it by one;
 *   <li>scale down: with no pending demand and no unavailable workspace, idle free workspaces that have been idle for
 *       {@code idleTimeout} are set {@code draining}, keeping {@code minIdle} idle and {@code min} in total;
 *   <li>scale up: workspaces are created in phase {@code provisioning} so that the free ones (current, idle or
 *       provisioning) reach {@code max(minIdle, min(demand, max))}, and the total reaches {@code min}; never past
 *       {@code max}. The demand is the ready tasks of the plan whose {@code workspaceSelector.pool} is this pool and that
 *       no workspace can take yet.
 * </ul>
 *
 * <p>A workspace being deleted (it has a {@code deletionTime}, and stays until its finalizers are removed) is no longer part
 * of its pool: it counts neither toward {@code min} and {@code max} nor as idle, and it is not patched or deleted again. Its
 * id stays taken until it is gone.
 *
 * <p>A new workspace goes on a host that matches {@code hostSelector}. A host is advertised by the workspaces its runner
 * registered (not counting those being deleted, drained by a runner shutdown, or broken without a runner lease): its
 * labels are the labels of those workspaces, and the selector key {@code host} matches its name. Hosts are
 * chosen by the fewest workspaces of the pool, then by name. A new workspace takes the id {@code <host>/<pool>/slot-<n>}, the
 * id the runner of that host uses for its slots, and is labelled {@code pool=<id>} and {@link #TEMPLATE_LABEL}. It has no
 * lease yet: the runner of its host takes it, provisions it and sets it {@code idle}. Until then the workspace health
 * operator sees no lease and marks it broken after its grace period.
 *
 * <p>A workspace without the {@link #TEMPLATE_LABEL} label (one registered by a runner before this operator) is adopted: the
 * label is set to the current template hash, and the pool is left alone for that cycle.
 *
 * <p>Idle times and shutdown grace periods are kept in memory: after a restart, they count from the first cycle that sees the
 * workspace. So is the size a rolling update keeps: after a restart during an update, it is the size the pool has then,
 * surged replacement included.
 *
 * <p>Runs as the {@code system:pool} principal, and leads through the lease {@code operator.pool} when an election is given.
 */
public final class PoolOperator implements AutoCloseable {

    /** The operator name: its leader lease is {@code operator.pool}. */
    public static final String NAME = "pool";

    /** Workspace label: the id of the pool the workspace belongs to. */
    public static final String POOL_LABEL = "pool";

    /** Workspace label: the hash of the pool template the workspace was provisioned from. */
    public static final String TEMPLATE_LABEL = "poolTemplate";

    /** The {@code shutdownGracePeriod} of a pool that sets none. */
    public static final Duration DEFAULT_SHUTDOWN_GRACE = Duration.ofHours(1);

    private static final Logger LOG = LoggerFactory.getLogger(PoolOperator.class);
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final int PAGE_SIZE = 500;
    private static final String POOL_TYPE = "workspace-pool";
    private static final String WORKSPACE_TYPE = "workspace";
    private static final String TASK_TYPE = "task";
    private static final String LEASE_TYPE = "lease";
    private static final String READY_LABEL = "ready";
    private static final String HOST_KEY = "host";
    private static final String DRAINING = "draining";
    private static final String DRAIN_REASON = "drainReason";
    private static final String RUNNER_SHUTDOWN = "runnerShutdown";
    private static final String PROVISIONING = "provisioning";
    private static final String BROKEN = "broken";
    private static final String IDLE = "idle";
    private static final Set<String> OPEN = Set.of("backlog", "unstarted", "started");

    private final ApiClient api;
    private final Clock clock;
    private final LeaderElection election;
    private final Duration period;
    private final ScheduledExecutorService executor;
    /** When each idle, free workspace was first seen idle; in memory only. */
    private final Map<Ref, Instant> idleSince = new HashMap<>();
    /** When each free, shutdown-drained or broken workspace was first seen without a runner lease; in memory only. */
    private final Map<Ref, Instant> abandonedSince = new HashMap<>();
    /** The size of each pool under a rolling update, as it was when the update was first seen; in memory only. */
    private final Map<Ref, Integer> rolloutSize = new HashMap<>();

    /**
     * @param api the client, running as {@code system:pool}
     * @param clock the time source for the idle timeouts
     * @param election the leader election, or {@code null} for a single replica that always leads
     * @param period the delay between two cycles
     */
    public PoolOperator(ApiClient api, Clock clock, LeaderElection election, Duration period) {
        this.api = api;
        this.clock = clock;
        this.election = election;
        this.period = period;
        this.executor = Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread thread = new Thread(runnable, "taskplan-pool");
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
            LOG.warn("pool cycle failed", e);
        }
    }

    /** One pool cycle over a fresh snapshot. */
    public synchronized void runCycle() {
        Instant now = clock.instant();
        List<Resource> pools = listAll(POOL_TYPE);
        if (pools.isEmpty()) {
            idleSince.clear();
            abandonedSince.clear();
            rolloutSize.clear();
            return;
        }
        // workspaces first: a lease or a task taken after this list is then not seen, which only delays a decision
        List<Resource> workspaces = listAll(WORKSPACE_TYPE);
        List<Resource> tasks = listAll(TASK_TYPE);
        Map<String, Map<String, String>> hosts = hosts(workspaces);
        Set<Ref> idle = new HashSet<>();
        Set<Ref> abandoned = new HashSet<>();
        for (Resource pool : pools) {
            try {
                reconcilePool(pool, workspaces, tasks, hosts, now, idle, abandoned);
            } catch (VersionConflictException conflict) {
                LOG.debug("pool {} or one of its workspaces changed; retrying next cycle", pool.id());
            } catch (ApiException e) {
                LOG.warn("pool {} failed: {}", pool.id(), e.getMessage());
            }
        }
        idleSince.keySet().retainAll(idle);
        abandonedSince.keySet().retainAll(abandoned);
        rolloutSize
                .keySet()
                .retainAll(pools.stream()
                        .map(pool -> new Ref(pool.plan(), pool.id()))
                        .toList());
    }

    private void reconcilePool(
            Resource pool,
            List<Resource> workspaces,
            List<Resource> tasks,
            Map<String, Map<String, String>> hosts,
            Instant now,
            Set<Ref> idle,
            Set<Ref> abandoned) {
        Spec spec = Spec.of(pool);
        if (spec == null) {
            LOG.warn("pool {} has no valid min, max or idleTimeout; not reconciled", pool.id());
            return;
        }
        String plan = pool.plan();
        List<Resource> mine = workspaces.stream()
                .filter(ws -> !ws.isDeleting())
                .filter(ws ->
                        plan.equals(ws.plan()) && pool.id().equals(ws.labels().get(POOL_LABEL)))
                .toList();

        boolean adopted = false;
        for (Resource ws : mine) {
            if (!ws.labels().containsKey(TEMPLATE_LABEL)) {
                ObjectNode patch = JSON.createObjectNode();
                patch.putObject("labels").put(TEMPLATE_LABEL, spec.hash());
                api.patch(ResourceKey.of(ws), patch, ws.version());
                LOG.info("workspace {} adopted by pool {}", ws.id(), pool.id());
                adopted = true;
            }
        }
        if (adopted) {
            return;
        }

        Set<String> bound = boundWorkspaces(tasks, plan);
        int demand = demand(tasks, plan, pool.id());

        // finished drains, and workspaces whose runner is gone: no run, no task and no lease left to keep
        List<Resource> live = new ArrayList<>();
        for (Resource ws : mine) {
            if (isRemovable(ws, spec, bound, now, abandoned)) {
                delete(ws);
            } else {
                live.add(ws);
            }
        }
        int total = live.size();
        long unavailable = live.stream().filter(ws -> !isServing(ws)).count();

        // rolling update: one out-of-date workspace at a time. Below max, one replacement is surged first,
        // then an out-of-date one is drained, so the pool keeps the size it had when the update started;
        // at max, the out-of-date one is drained and deleted, then the replacement is created.
        Ref poolRef = new Ref(plan, pool.id());
        boolean stale = live.stream().anyMatch(ws -> !isCurrent(ws, spec));
        if (stale) {
            int size = (int)
                    live.stream().filter(ws -> !DRAINING.equals(phase(ws))).count();
            rolloutSize.putIfAbsent(poolRef, Math.max(size, spec.min()));
        }
        Integer size = rolloutSize.get(poolRef);
        boolean drained = false;
        // the total the rolling update asks for: one above the size of the pool while surging
        int wanted = 0;
        if (size != null && unavailable == 0) {
            Optional<Resource> outdated = live.stream()
                    .filter(ws -> !isCurrent(ws, spec))
                    .filter(ws -> isIdleFree(ws, bound))
                    .min(Comparator.comparing(Resource::id));
            if (outdated.isEmpty()) {
                wanted = size;
                if (!stale && total >= size) {
                    rolloutSize.remove(poolRef);
                }
            } else if (total <= size && total < spec.max()) {
                wanted = size + 1;
            } else {
                drain(outdated.get(), "out of date");
                drained = true;
                unavailable++;
            }
        }
        boolean surge = wanted > total;

        // idle bookkeeping for the scale down
        List<Resource> idleFree = new ArrayList<>();
        for (Resource ws : live) {
            if (isIdleFree(ws, bound)) {
                Ref ref = new Ref(plan, ws.id());
                idleSince.putIfAbsent(ref, now);
                idle.add(ref);
                idleFree.add(ws);
            }
        }

        // scale down: idle long enough, with no demand, and only when nothing else is unavailable
        if (!drained && !surge && unavailable == 0 && demand == 0 && spec.idleTimeout() != null) {
            List<Resource> expired = idleFree.stream()
                    .filter(ws ->
                            !now.isBefore(idleSince.get(new Ref(plan, ws.id())).plus(spec.idleTimeout())))
                    .sorted(Comparator.<Resource, Instant>comparing(ws -> idleSince.get(new Ref(plan, ws.id()))))
                    .toList();
            int removable = Math.min(expired.size(), Math.min(idleFree.size() - spec.minIdle(), total - spec.min()));
            for (int i = 0; i < removable; i++) {
                drain(expired.get(i), "idle for " + spec.idleTimeout());
            }
            if (removable > 0) {
                // a rolling update in progress must not bring back what is scaled down
                rolloutSize.computeIfPresent(poolRef, (ref, kept) -> Math.min(kept, total - removable));
            }
        }

        // scale up: free workspaces for the demand and the minimum idle count, total between min and max
        int free = (int) live.stream()
                .filter(ws -> isCurrent(ws, spec))
                .filter(ws -> IDLE.equals(phase(ws)) || PROVISIONING.equals(phase(ws)))
                .filter(ws -> isFree(ws, bound))
                .count();
        int target = Math.min(spec.max(), Math.max(spec.minIdle(), demand));
        int need = Math.min(spec.max() - total, Math.max(target - free, spec.min() - total));
        need = Math.max(need, Math.min(wanted, spec.max()) - total);
        // a cycle that drains creates nothing: at most one workspace is unavailable at a time
        if (need > 0 && !drained) {
            create(pool, spec, mine, workspaces, hosts, need, now);
        }
    }

    /**
     * Whether a workspace is to be deleted now: free, and either drained (after a runner shutdown, only once its runner is
     * taken as removed) or broken with its runner taken as removed.
     */
    private boolean isRemovable(Resource ws, Spec spec, Set<String> bound, Instant now, Set<Ref> abandoned) {
        if (!isFree(ws, bound)) {
            return false;
        }
        if (DRAINING.equals(phase(ws))) {
            return !drainedByShutdown(ws) || isAbandoned(ws, spec, now, abandoned);
        }
        return BROKEN.equals(phase(ws)) && isAbandoned(ws, spec, now, abandoned);
    }

    /**
     * Whether no runner has held a lease on a workspace for the grace period of its pool: its runner is
     * taken as removed. Records in {@code abandoned} the workspaces whose period is running.
     */
    private boolean isAbandoned(Resource ws, Spec spec, Instant now, Set<Ref> abandoned) {
        if (spec.shutdownGrace() == null) {
            return false;
        }
        if (isLeased(ws)) {
            // the runner is there: it reactivates or reprovisions the workspace
            return false;
        }
        Ref ref = new Ref(ws.plan(), ws.id());
        abandoned.add(ref);
        Instant since = abandonedSince.computeIfAbsent(ref, r -> now);
        return !now.isBefore(since.plus(spec.shutdownGrace()));
    }

    private boolean isLeased(Resource ws) {
        try {
            api.get(new ResourceKey(LEASE_TYPE, ws.plan(), ws.id()));
            return true;
        } catch (NotFoundException noLease) {
            return false;
        }
    }

    /** Creates up to {@code count} workspaces of the pool, each on the host that holds the fewest of its workspaces. */
    private void create(
            Resource pool,
            Spec spec,
            List<Resource> mine,
            List<Resource> workspaces,
            Map<String, Map<String, String>> hosts,
            int count,
            Instant now) {
        String plan = pool.plan();
        Set<String> planIds = new HashSet<>();
        // an id is unique across the plan tree: the ancestors and sub-plans of the pool's plan count too
        workspaces.stream()
                .filter(ws -> PlanPath.isWithin(ws.plan(), plan) || PlanPath.isWithin(plan, ws.plan()))
                .forEach(ws -> planIds.add(ws.id()));
        Map<String, Integer> load = new HashMap<>();
        mine.forEach(ws -> {
            String host = text(ws.body(), "host");
            if (host != null) {
                load.merge(host, 1, Integer::sum);
            }
        });
        for (int i = 0; i < count; i++) {
            Optional<String> host = hosts.entrySet().stream()
                    .filter(e -> matches(spec.hostSelector(), e.getKey(), e.getValue()))
                    .map(Map.Entry::getKey)
                    .min(Comparator.<String>comparingInt(h -> load.getOrDefault(h, 0))
                            .thenComparing(Comparator.naturalOrder()));
            if (host.isEmpty()) {
                LOG.info("pool {}: no host matches {}; no workspace created", pool.id(), spec.hostSelector());
                return;
            }
            int slot = 1;
            while (planIds.contains(slotId(host.get(), pool.id(), slot))) {
                slot++;
            }
            String id = slotId(host.get(), pool.id(), slot);
            api.create(plan, WORKSPACE_TYPE, workspaceBody(id, host.get(), slot, pool, spec, now));
            planIds.add(id);
            load.merge(host.get(), 1, Integer::sum);
            LOG.info("workspace {} created by pool {}", id, pool.id());
        }
    }

    private static ObjectNode workspaceBody(String id, String host, int slot, Resource pool, Spec spec, Instant now) {
        JsonNode template = spec.template();
        ObjectNode body = JSON.createObjectNode();
        body.put("id", id);
        body.put("host", host);
        // relative to the root of the runner that provisions the slot
        body.put("path", "slots/" + slot);
        body.put("repository", template.path("repository").asString());
        body.put("baseRef", template.path("baseRef").asString());
        if (template.has("submodules")) {
            body.set("submodules", template.get("submodules"));
        }
        if (template.has("sparsePaths")) {
            body.set("sparsePaths", template.get("sparsePaths"));
        }
        if (template.path("executors").isArray() && !template.path("executors").isEmpty()) {
            body.set("executors", template.get("executors"));
        } else {
            body.putArray("executors").add("shell");
        }
        ObjectNode labels = body.putObject("labels");
        if (template.path("labels").isObject()) {
            template.path("labels")
                    .properties()
                    .forEach(e -> labels.put(e.getKey(), e.getValue().asString()));
        }
        labels.put(POOL_LABEL, pool.id());
        labels.put(TEMPLATE_LABEL, spec.hash());
        body.put("phase", PROVISIONING);
        body.put("lastHeartbeatTime", now.toString());
        return body;
    }

    private void drain(Resource ws, String reason) {
        // a mark left from an earlier runner shutdown would keep the workspace from being deleted
        ObjectNode patch = JSON.createObjectNode().put("phase", DRAINING).putNull(DRAIN_REASON);
        api.patch(ResourceKey.of(ws), patch, ws.version());
        LOG.info("workspace {} draining: {}", ws.id(), reason);
    }

    /** Deletes the workspace, then its lease when it has one. */
    private void delete(Resource ws) {
        api.delete(ResourceKey.of(ws), ws.version());
        try {
            api.delete(new ResourceKey(LEASE_TYPE, ws.plan(), ws.id()), null);
        } catch (NotFoundException noLease) {
            LOG.debug("workspace {} holds no lease", ws.id());
        }
        LOG.info("workspace {} deleted", ws.id());
    }

    /** The workspaces a task of the plan or of a sub-plan is bound to with an open status. */
    private static Set<String> boundWorkspaces(List<Resource> tasks, String plan) {
        Set<String> bound = new HashSet<>();
        for (Resource task : tasks) {
            String workspace = text(task.body(), "workspace");
            if (workspace != null && PlanPath.isWithin(task.plan(), plan) && isOpen(task)) {
                bound.add(workspace);
            }
        }
        return bound;
    }

    /**
     * The ready tasks of the plan or of a sub-plan that have a {@code shellCommand}, select this pool and that no workspace is
     * bound to.
     */
    private static int demand(List<Resource> tasks, String plan, String pool) {
        int demand = 0;
        for (Resource task : tasks) {
            if (PlanPath.isWithin(task.plan(), plan)
                    && isOpen(task)
                    && text(task.body(), "workspace") == null
                    && "true".equals(task.labels().get(READY_LABEL))
                    && !SchedulerRules.EXHAUSTED.equals(task.labels().get(SchedulerRules.SCHEDULE_LABEL))
                    && SchedulerRules.hasShellCommand(task)
                    && pool.equals(text(task.body().path("workspaceSelector"), "pool"))) {
                demand++;
            }
        }
        return demand;
    }

    /** A task without a status is open. */
    private static boolean isOpen(Resource task) {
        String status = text(task.body(), "status");
        return status == null || OPEN.contains(status);
    }

    private static boolean drainedByShutdown(Resource ws) {
        return RUNNER_SHUTDOWN.equals(text(ws.body(), DRAIN_REASON));
    }

    /** A workspace is in use by a run, or bound by an open task: it must not be deleted. */
    private static boolean isFree(Resource ws, Set<String> bound) {
        return !inUse(ws) && !bound.contains(ws.id());
    }

    private static boolean isIdleFree(Resource ws, Set<String> bound) {
        return IDLE.equals(phase(ws)) && isFree(ws, bound);
    }

    /** Draining, provisioning or broken: a workspace that does not take work now. */
    private static boolean isServing(Resource ws) {
        String phase = phase(ws);
        return !DRAINING.equals(phase) && !PROVISIONING.equals(phase) && !BROKEN.equals(phase);
    }

    private static boolean isCurrent(Resource ws, Spec spec) {
        if (!spec.hash().equals(ws.labels().get(TEMPLATE_LABEL))) {
            return false;
        }
        return spec.maxReuses() == null || ws.body().path("reuseCount").asInt(0) < spec.maxReuses();
    }

    private static boolean inUse(Resource ws) {
        JsonNode usage = ws.body().path("usage");
        return usage.path("readWrite").isString() || !usage.path("readOnly").isEmpty();
    }

    private static String phase(Resource ws) {
        return text(ws.body(), "phase");
    }

    /** The labels of each host: those of its workspaces, keyed by name in the host map. */
    private Map<String, Map<String, String>> hosts(List<Resource> workspaces) {
        Map<String, Map<String, String>> hosts = new TreeMap<>();
        for (Resource ws : workspaces) {
            String host = text(ws.body(), "host");
            boolean gone = ws.isDeleting()
                    || (DRAINING.equals(phase(ws)) && drainedByShutdown(ws))
                    || (BROKEN.equals(phase(ws)) && !isLeased(ws));
            if (host != null && !gone) {
                hosts.computeIfAbsent(host, h -> new LinkedHashMap<>()).putAll(ws.labels());
            }
        }
        return hosts;
    }

    /** Whether a host matches every pair of the selector; the key {@code host} stands for the host name. */
    private static boolean matches(Map<String, String> selector, String host, Map<String, String> labels) {
        for (Map.Entry<String, String> pair : selector.entrySet()) {
            String value = HOST_KEY.equals(pair.getKey()) ? host : labels.get(pair.getKey());
            if (!pair.getValue().equals(value)) {
                return false;
            }
        }
        return true;
    }

    private static String slotId(String host, String pool, int slot) {
        return host + "/" + pool + "/slot-" + slot;
    }

    private static String text(JsonNode node, String field) {
        JsonNode value = node.path(field);
        return value.isString() ? value.stringValue() : null;
    }

    /** The hash of a pool template: the SHA-256 of its JSON with the keys sorted, first 16 hex digits. */
    static String templateHash(JsonNode template) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(JSON.writeValueAsString(sorted(template)).getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest, 0, 8);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is not available", e);
        }
    }

    private static JsonNode sorted(JsonNode node) {
        if (node.isObject()) {
            Map<String, JsonNode> fields = new TreeMap<>();
            node.properties().forEach(e -> fields.put(e.getKey(), e.getValue()));
            ObjectNode out = JSON.createObjectNode();
            fields.forEach((key, value) -> out.set(key, sorted(value)));
            return out;
        }
        if (node.isArray()) {
            var out = JSON.createArrayNode();
            node.forEach(item -> out.add(sorted(item)));
            return out;
        }
        return node;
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

    /**
     * The scale of a pool, read from its body.
     *
     * @param hash the hash of the template
     * @param template the template object
     * @param min the minimum total
     * @param max the maximum total
     * @param minIdle the idle (or provisioning) workspaces kept ready
     * @param idleTimeout how long an idle workspace may stay above {@code minIdle}, or null for no scale down
     * @param maxReuses the reuse count that forces a reprovision, or null
     * @param shutdownGrace how long a shutdown-drained or broken workspace waits for its runner, or null to wait forever
     * @param hostSelector the labels a host must have, as in {@code hostSelector}
     */
    record Spec(
            String hash,
            JsonNode template,
            int min,
            int max,
            int minIdle,
            Duration idleTimeout,
            Integer maxReuses,
            Duration shutdownGrace,
            Map<String, String> hostSelector) {

        /** The spec of the pool, or null when its min or max is not usable. */
        static Spec of(Resource pool) {
            JsonNode body = pool.body();
            int min = body.path("min").asInt(-1);
            int max = body.path("max").asInt(0);
            if (min < 0 || max < 1 || min > max || !body.path("template").isObject()) {
                return null;
            }
            Duration idleTimeout = duration(pool, "idleTimeout", null);
            Integer maxReuses =
                    body.path("maxReuses").isInt() ? body.path("maxReuses").asInt() : null;
            Map<String, String> selector = new LinkedHashMap<>();
            body.path("hostSelector")
                    .properties()
                    .forEach(e -> selector.put(e.getKey(), e.getValue().asString()));
            JsonNode template = body.get("template");
            return new Spec(
                    templateHash(template),
                    template,
                    min,
                    max,
                    Math.max(0, body.path("minIdle").asInt(0)),
                    idleTimeout,
                    maxReuses,
                    duration(pool, "shutdownGracePeriod", DEFAULT_SHUTDOWN_GRACE),
                    selector);
        }

        /** The duration in {@code field}: {@code absent} when the pool has none, null when it cannot be read. */
        private static Duration duration(Resource pool, String field, Duration absent) {
            String value = text(pool.body(), field);
            if (value == null) {
                return absent;
            }
            try {
                return Duration.parse(value);
            } catch (DateTimeParseException e) {
                LOG.warn("pool {} field {} is not a duration: {}", pool.id(), field, value);
                return null;
            }
        }
    }
}
