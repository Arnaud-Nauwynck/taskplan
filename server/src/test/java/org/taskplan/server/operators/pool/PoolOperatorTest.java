package org.taskplan.server.operators.pool;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import org.junit.jupiter.api.Test;
import org.taskplan.server.core.ApiExceptions.NotFoundException;
import org.taskplan.server.core.ApiExceptions.VersionConflictException;
import org.taskplan.server.core.ListResult;
import org.taskplan.server.core.Resource;
import org.taskplan.server.core.ResourceKey;
import org.taskplan.server.operators.client.ApiClient;
import org.taskplan.server.watch.WatchItem;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

class PoolOperatorTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final Instant T0 = Instant.parse("2026-12-22T10:00:00Z");
    private static final String PLAN = "root";

    /** A clock the test moves forward. */
    static final class MutableClock extends Clock {
        Instant now = T0;

        @Override
        public ZoneId getZone() {
            return ZoneId.of("UTC");
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }

    /** An in-memory store with the write semantics the pool operator relies on: merge-patch, compare-and-set, create and delete. */
    static final class FakeApi implements ApiClient {
        final Map<String, Resource> store = new LinkedHashMap<>();
        long revision = 1;

        void put(String type, String id, Map<String, String> labels, ObjectNode body) {
            store.put(
                    type + "/" + PLAN + "/" + id,
                    new Resource(type, PLAN, id, revision++, T0, T0, "u", "u", labels, null, body));
        }

        @Override
        public Resource get(ResourceKey key) {
            Resource found = store.get(key.type() + "/" + key.plan() + "/" + key.id());
            if (found == null) {
                throw new NotFoundException("not found", key.toString());
            }
            return found;
        }

        @Override
        public ListResult list(ListOptions options) {
            List<Resource> items = new ArrayList<>();
            for (Resource r : store.values()) {
                if (r.type().equals(options.type())) {
                    items.add(r);
                }
            }
            return new ListResult(items, revision, null);
        }

        @Override
        public synchronized Resource create(String plan, String type, ObjectNode wire) {
            ObjectNode body = wire.deepCopy();
            String id = body.get("id").asString();
            Map<String, String> labels = new HashMap<>();
            body.path("labels")
                    .properties()
                    .forEach(e -> labels.put(e.getKey(), e.getValue().asString()));
            body.remove("labels");
            body.remove("id");
            Resource created = new Resource(type, plan, id, revision++, T0, T0, "u", "u", labels, null, body);
            store.put(type + "/" + plan + "/" + id, created);
            return created;
        }

        @Override
        public synchronized Resource patch(ResourceKey key, ObjectNode patch, Long expectedVersion) {
            Resource current = get(key);
            if (expectedVersion != null && expectedVersion != current.version()) {
                throw new VersionConflictException("stale", key.toString());
            }
            ObjectNode body = current.body().deepCopy();
            Map<String, String> labels = new HashMap<>(current.labels());
            patch.properties().forEach(e -> {
                if (e.getKey().equals("labels")) {
                    e.getValue().properties().forEach(l -> {
                        if (l.getValue().isNull()) {
                            labels.remove(l.getKey());
                        } else {
                            labels.put(l.getKey(), l.getValue().asString());
                        }
                    });
                } else {
                    body.set(e.getKey(), e.getValue());
                }
            });
            Resource next = new Resource(
                    current.type(),
                    current.plan(),
                    current.id(),
                    revision++,
                    T0,
                    T0,
                    current.createdBy(),
                    current.updatedBy(),
                    labels,
                    null,
                    body);
            store.put(key.type() + "/" + key.plan() + "/" + key.id(), next);
            return next;
        }

        @Override
        public synchronized Resource delete(ResourceKey key, Long expectedVersion) {
            Resource current = get(key);
            if (expectedVersion != null && expectedVersion != current.version()) {
                throw new VersionConflictException("stale", key.toString());
            }
            store.remove(key.type() + "/" + key.plan() + "/" + key.id());
            return current;
        }

        @Override
        public ApiWatch watch(WatchOptions options) {
            return new ApiWatch() {
                @Override
                public WatchItem next(Duration idle) {
                    return null;
                }

                @Override
                public void close() {}
            };
        }
    }

    private final FakeApi api = new FakeApi();
    private final MutableClock clock = new MutableClock();
    private final PoolOperator operator = new PoolOperator(api, clock, null, Duration.ofSeconds(5));

    @Test
    void scalesUpToMinIdleOnTheHostsOfTheFleet() {
        host("h1", Map.of());
        pool("p", 0, 5, 2, null, null, Map.of(), "r1");

        operator.runCycle();

        assertThat(ids("p")).containsExactly("h1/p/slot-1", "h1/p/slot-2");
        assertThat(phase("h1/p/slot-1")).isEqualTo("provisioning");
        assertThat(api.store.get("workspace/root/h1/p/slot-1").labels())
                .containsEntry("pool", "p")
                .containsKey(PoolOperator.TEMPLATE_LABEL);

        // provisioning workspaces are free: nothing more is created
        operator.runCycle();

        assertThat(ids("p")).hasSize(2);
    }

    @Test
    void pendingDemandScalesUpButNeverPastMax() {
        host("h1", Map.of());
        pool("p", 0, 3, 0, null, null, Map.of(), "r1");
        for (int i = 1; i <= 5; i++) {
            task("t" + i, "unstarted", "p");
        }

        operator.runCycle();

        assertThat(ids("p")).hasSize(3);
    }

    @Test
    void hostSelectorKeepsWorkspacesOnMatchingHosts() {
        host("h1", Map.of("gpu", "yes"));
        host("h2", Map.of());
        pool("p", 0, 4, 2, null, null, Map.of("gpu", "yes"), "r1");

        operator.runCycle();

        assertThat(ids("p")).containsExactly("h1/p/slot-1", "h1/p/slot-2");
    }

    @Test
    void hostSelectorCanNameTheHost() {
        host("h1", Map.of());
        host("h2", Map.of());
        pool("p", 0, 4, 1, null, null, Map.of("host", "h2"), "r1");

        operator.runCycle();

        assertThat(ids("p")).containsExactly("h2/p/slot-1");
    }

    @Test
    void scalesDownAfterTheIdleTimeoutButKeepsMinIdleAndMin() {
        host("h1", Map.of());
        pool("p", 1, 4, 1, "PT10M", null, Map.of(), "r1");
        String hash = PoolOperator.templateHash(template("r1"));
        for (int i = 1; i <= 3; i++) {
            workspace("h1/p/slot-" + i, "idle", hash, 0, null);
        }

        operator.runCycle();
        assertThat(phases("p")).containsOnly("idle");

        clock.now = T0.plus(Duration.ofMinutes(11));
        operator.runCycle();
        assertThat(phases("p")).containsExactlyInAnyOrder("draining", "draining", "idle");

        operator.runCycle();
        assertThat(ids("p")).hasSize(1);
        assertThat(phases("p")).containsExactly("idle");
    }

    @Test
    void aDrainingWorkspaceInUseIsKept() {
        host("h1", Map.of());
        pool("p", 0, 4, 0, null, null, Map.of(), "r1");
        String hash = PoolOperator.templateHash(template("r1"));
        workspace("h1/p/slot-1", "draining", hash, 0, "2026-12-22:1");

        operator.runCycle();

        assertThat(ids("p")).containsExactly("h1/p/slot-1");
    }

    @Test
    void rollingUpdateReplacesEveryWorkspaceWithAtMostOneDrainingAtATime() {
        host("h1", Map.of());
        pool("p", 2, 3, 1, null, null, Map.of(), "r1");
        String oldHash = PoolOperator.templateHash(template("r1"));
        operator.runCycle();
        runnerStep();
        assertThat(phases("p")).containsOnly("idle");
        assertThat(hashes("p")).containsOnly(oldHash);

        pool("p", 2, 3, 1, null, null, Map.of(), "r2");
        String newHash = PoolOperator.templateHash(template("r2"));
        for (int cycle = 0; cycle < 30; cycle++) {
            runnerStep();
            operator.runCycle();
            assertThat(phases("p").stream()
                            .filter(s -> s.equals("draining") || s.equals("provisioning"))
                            .count())
                    .isLessThanOrEqualTo(1);
            assertThat(ids("p")).hasSizeBetween(2, 3);
        }

        runnerStep();
        assertThat(ids("p")).hasSize(2);
        assertThat(hashes("p")).containsOnly(newHash);
        assertThat(phases("p")).containsOnly("idle");
    }

    @Test
    void aTemplateChangeSurgesOneWorkspaceAtATimeAndKeepsThePoolSize() {
        host("h1", Map.of());
        pool("p", 2, 10, 0, null, null, Map.of(), "r1");

        assertRollingUpdateKeepsSize(2, 10);
    }

    @Test
    void aTemplateChangeKeepsTheSizeOfAPoolAboveMin() {
        host("h1", Map.of());
        pool("p", 2, 10, 1, null, null, Map.of(), "r1");

        assertRollingUpdateKeepsSize(5, 10);
    }

    @Test
    void aTemplateChangeAtMaxEndsWithAsManyWorkspaces() {
        host("h1", Map.of());
        pool("p", 0, 3, 0, null, null, Map.of(), "r1");

        assertRollingUpdateKeepsSize(3, 3);
    }

    /** Changes the template of pool {@code p}, which holds {@code size} idle workspaces, and runs the update. */
    private void assertRollingUpdateKeepsSize(int size, int max) {
        String oldHash = PoolOperator.templateHash(template("r1"));
        for (int i = 1; i <= size; i++) {
            workspace("h1/p/slot-" + i, "idle", oldHash, 0, null);
        }
        ObjectNode change = JSON.createObjectNode();
        change.set("template", template("r2"));
        api.patch(new ResourceKey("workspace-pool", PLAN, "p"), change, null);

        for (int cycle = 0; cycle < 60; cycle++) {
            runnerStep();
            operator.runCycle();
            assertThat(ids("p")).hasSizeBetween(size - 1, Math.min(size + 1, max));
        }
        runnerStep();

        assertThat(ids("p")).hasSize(size);
        assertThat(hashes("p")).containsOnly(PoolOperator.templateHash(template("r2")));
        assertThat(phases("p")).containsOnly("idle");
    }

    @Test
    void aWorkspaceAtMaxReusesIsReplaced() {
        host("h1", Map.of());
        pool("p", 1, 2, 1, null, 2, Map.of(), "r1");
        String hash = PoolOperator.templateHash(template("r1"));
        workspace("h1/p/slot-1", "idle", hash, 2, null);

        for (int cycle = 0; cycle < 10; cycle++) {
            runnerStep();
            operator.runCycle();
        }
        runnerStep();

        assertThat(ids("p")).hasSize(1).doesNotContain("h1/p/slot-1");
        assertThat(phases("p")).containsOnly("idle");
    }

    @Test
    void runnerRegisteredWorkspacesWithoutTheTemplateLabelAreAdopted() {
        host("h1", Map.of());
        pool("p", 0, 4, 0, null, null, Map.of(), "r1");
        String hash = PoolOperator.templateHash(template("r1"));
        workspace("h1/p/slot-1", "idle", null, 0, null);

        operator.runCycle();

        assertThat(api.store.get("workspace/root/h1/p/slot-1").labels())
                .containsEntry(PoolOperator.TEMPLATE_LABEL, hash);
        assertThat(ids("p")).hasSize(1);
    }

    @Test
    void aWorkspaceBeingDeletedIsNotCountedTowardMinIdleOrMax() {
        host("h1", Map.of());
        pool("p", 1, 1, 1, null, null, Map.of(), "r1");
        workspace("h1/p/slot-1", "idle", PoolOperator.templateHash(template("r1")), 0, null);
        deleting("h1/p/slot-1");

        operator.runCycle();

        // the replacement takes a new slot: the old id stays taken until the runner has cleaned it
        assertThat(ids("p")).containsExactly("h1/p/slot-1", "h1/p/slot-2");
        assertThat(phase("h1/p/slot-2")).isEqualTo("provisioning");

        operator.runCycle();

        assertThat(ids("p")).hasSize(2);
    }

    @Test
    void aTaskWithoutStatusIsOpenForDemandAndBinding() {
        host("h1", Map.of());
        pool("p", 0, 4, 0, null, null, Map.of(), "r1");
        workspace("h1/p/slot-1", "draining", PoolOperator.templateHash(template("r1")), 0, null);
        api.put("task", "bound", Map.of(), JSON.createObjectNode().put("workspace", "h1/p/slot-1"));
        ObjectNode pending = JSON.createObjectNode().put("shellCommand", "true");
        pending.putObject("workspaceSelector").put("pool", "p");
        api.put("task", "pending", Map.of("ready", "true"), pending);

        operator.runCycle();

        // the bound task keeps the draining workspace; the pending one asks for a new workspace
        assertThat(ids("p")).containsExactly("h1/p/slot-1", "h1/p/slot-2");
    }

    @Test
    void aDrainingWorkspaceBeingDeletedIsNotDeletedAgain() {
        host("h1", Map.of());
        pool("p", 0, 4, 0, null, null, Map.of(), "r1");
        workspace("h1/p/slot-1", "draining", PoolOperator.templateHash(template("r1")), 0, null);
        deleting("h1/p/slot-1");

        operator.runCycle();

        assertThat(ids("p")).containsExactly("h1/p/slot-1");
    }

    @Test
    void aWorkspaceDrainedByARunnerShutdownIsKept() {
        host("h1", Map.of());
        pool("p", 1, 4, 0, null, null, Map.of(), "r1");
        String hash = PoolOperator.templateHash(template("r1"));
        workspace("h1/p/slot-1", "draining", hash, 0, null);
        workspace("h1/p/slot-2", "draining", hash, 0, null);
        markShutdownDrain("h1/p/slot-1");

        operator.runCycle();
        operator.runCycle();

        assertThat(ids("p")).containsExactly("h1/p/slot-1");
        assertThat(phase("h1/p/slot-1")).isEqualTo("draining");
    }

    @Test
    void aDrainByThePoolDropsAnEarlierShutdownMark() {
        host("h1", Map.of());
        pool("p", 0, 4, 0, "PT10M", null, Map.of(), "r1");
        workspace("h1/p/slot-1", "idle", PoolOperator.templateHash(template("r1")), 0, null);
        markShutdownDrain("h1/p/slot-1");

        operator.runCycle();
        clock.now = T0.plus(Duration.ofMinutes(11));
        operator.runCycle();
        operator.runCycle();

        assertThat(ids("p")).isEmpty();
    }

    @Test
    void aShutdownDrainedWorkspaceIsDeletedWhenNoRunnerReturnsWithinTheGracePeriod() {
        host("h1", Map.of());
        pool("p", 0, 4, 0, null, null, Map.of(), "r1");
        shutdownDrained("h1/p/slot-1");

        operator.runCycle();
        clock.now = T0.plus(PoolOperator.DEFAULT_SHUTDOWN_GRACE).minusSeconds(1);
        operator.runCycle();
        assertThat(ids("p")).containsExactly("h1/p/slot-1");

        clock.now = T0.plus(PoolOperator.DEFAULT_SHUTDOWN_GRACE);
        operator.runCycle();
        assertThat(ids("p")).isEmpty();
    }

    @Test
    void theShutdownGracePeriodOfThePoolAppliesAndRestartsWhenTheRunnerTakesItsLease() {
        host("h1", Map.of());
        pool("p", 0, 4, 0, null, null, Map.of(), "r1");
        ObjectNode grace = JSON.createObjectNode().put("shutdownGracePeriod", "PT10M");
        api.patch(new ResourceKey("workspace-pool", PLAN, "p"), grace, null);
        shutdownDrained("h1/p/slot-1");

        operator.runCycle();
        api.put("lease", "h1/p/slot-1", Map.of(), JSON.createObjectNode().put("resourceType", "workspace"));
        clock.now = T0.plus(Duration.ofMinutes(11));
        operator.runCycle();
        assertThat(ids("p")).containsExactly("h1/p/slot-1");

        api.delete(new ResourceKey("lease", PLAN, "h1/p/slot-1"), null);
        operator.runCycle();
        clock.now = clock.now.plus(Duration.ofMinutes(9));
        operator.runCycle();
        assertThat(ids("p")).containsExactly("h1/p/slot-1");

        clock.now = clock.now.plus(Duration.ofMinutes(1));
        operator.runCycle();
        assertThat(ids("p")).isEmpty();
    }

    @Test
    void theReplacementOfAnAbandonedWorkspaceDoesNotGoToItsHost() {
        host("h2", Map.of());
        pool("p", 1, 1, 0, null, null, Map.of(), "r1");
        shutdownDrained("h1/p/slot-1");

        operator.runCycle();
        clock.now = T0.plus(PoolOperator.DEFAULT_SHUTDOWN_GRACE);
        operator.runCycle();

        assertThat(ids("p")).containsExactly("h2/p/slot-1");
    }

    @Test
    void aBrokenWorkspaceIsDeletedWhenNoRunnerReturnsWithinTheGracePeriod() {
        host("h2", Map.of());
        pool("p", 1, 1, 0, null, null, Map.of(), "r1");
        workspace("h1/p/slot-1", "broken", PoolOperator.templateHash(template("r1")), 0, null);

        operator.runCycle();
        clock.now = T0.plus(PoolOperator.DEFAULT_SHUTDOWN_GRACE).minusSeconds(1);
        operator.runCycle();
        assertThat(ids("p")).containsExactly("h1/p/slot-1");

        clock.now = T0.plus(PoolOperator.DEFAULT_SHUTDOWN_GRACE);
        operator.runCycle();
        assertThat(ids("p")).containsExactly("h2/p/slot-1");
    }

    @Test
    void aBrokenWorkspaceIsKeptWhileItsRunnerHoldsItsLeaseOrATaskIsBoundToIt() {
        host("h1", Map.of());
        pool("p", 0, 4, 0, null, null, Map.of(), "r1");
        String hash = PoolOperator.templateHash(template("r1"));
        workspace("h1/p/slot-1", "broken", hash, 0, null);
        workspace("h1/p/slot-2", "broken", hash, 0, null);
        api.put("lease", "h1/p/slot-1", Map.of(), JSON.createObjectNode().put("resourceType", "workspace"));
        ObjectNode task = JSON.createObjectNode().put("status", "started").put("workspace", "h1/p/slot-2");
        api.put("task", "t1", Map.of(), task);

        operator.runCycle();
        clock.now = T0.plus(PoolOperator.DEFAULT_SHUTDOWN_GRACE.multipliedBy(2));
        operator.runCycle();

        assertThat(ids("p")).containsExactly("h1/p/slot-1", "h1/p/slot-2");
    }

    private void shutdownDrained(String id) {
        workspace(id, "draining", PoolOperator.templateHash(template("r1")), 0, null);
        markShutdownDrain(id);
    }

    private void markShutdownDrain(String id) {
        ObjectNode patch = JSON.createObjectNode().put("drainReason", "runnerShutdown");
        api.patch(new ResourceKey("workspace", PLAN, id), patch, null);
    }

    /** Marks a workspace as deleted while its finalizer is still on it. */
    private void deleting(String id) {
        Resource ws = api.store.get("workspace/root/" + id);
        api.store.put(
                "workspace/root/" + id,
                new Resource(
                        ws.type(),
                        ws.plan(),
                        ws.id(),
                        ws.version(),
                        T0,
                        T0,
                        "u",
                        "u",
                        ws.labels(),
                        null,
                        ws.body(),
                        List.of(),
                        List.of("runner.taskplan/cleanup"),
                        T0));
    }

    /** A fake runner: each provisioning workspace takes its lease and becomes idle. */
    private void runnerStep() {
        for (Resource ws : new ArrayList<>(api.store.values())) {
            if (ws.type().equals("workspace")
                    && "provisioning".equals(ws.body().path("phase").asString())) {
                api.patch(ResourceKey.of(ws), JSON.createObjectNode().put("phase", "idle"), ws.version());
                api.put("lease", ws.id(), Map.of(), JSON.createObjectNode().put("resourceType", "workspace"));
            }
        }
    }

    private void host(String name, Map<String, String> labels) {
        ObjectNode body = JSON.createObjectNode().put("host", name).put("phase", "idle");
        body.put("path", "/x").put("repository", "r").put("baseRef", "main");
        body.putArray("executors").add("shell");
        body.put("lastHeartbeatTime", T0.toString());
        Map<String, String> all = new LinkedHashMap<>(labels);
        all.put("pool", "elsewhere");
        api.put("workspace", name + "/elsewhere/slot-1", all, body);
    }

    private static ObjectNode template(String repository) {
        ObjectNode template =
                JSON.createObjectNode().put("repository", repository).put("baseRef", "main");
        template.putArray("executors").add("shell");
        return template;
    }

    private void pool(
            String id,
            int min,
            int max,
            int minIdle,
            String idleTimeout,
            Integer maxReuses,
            Map<String, String> hostSelector,
            String repository) {
        ObjectNode body =
                JSON.createObjectNode().put("min", min).put("max", max).put("minIdle", minIdle);
        body.set("template", template(repository));
        if (idleTimeout != null) {
            body.put("idleTimeout", idleTimeout);
        }
        if (maxReuses != null) {
            body.put("maxReuses", maxReuses);
        }
        ObjectNode selector = body.putObject("hostSelector");
        hostSelector.forEach(selector::put);
        api.put("workspace-pool", id, Map.of(), body);
    }

    private void task(String id, String status, String pool) {
        ObjectNode body = JSON.createObjectNode().put("status", status).put("shellCommand", "true");
        body.putObject("workspaceSelector").put("pool", pool);
        api.put("task", id, Map.of("ready", "true"), body);
    }

    private void workspace(String name, String phase, String hash, int reuses, String readWrite) {
        ObjectNode body = JSON.createObjectNode().put("phase", phase).put("host", name.substring(0, name.indexOf('/')));
        body.put("path", "/x").put("repository", "r1").put("baseRef", "main");
        body.put("lastHeartbeatTime", T0.toString());
        body.put("reuseCount", reuses);
        body.putArray("executors").add("shell");
        ObjectNode usage = body.putObject("usage");
        if (readWrite == null) {
            usage.putNull("readWrite");
        } else {
            usage.put("readWrite", readWrite);
        }
        usage.putArray("readOnly");
        Map<String, String> labels = new LinkedHashMap<>();
        labels.put("pool", "p");
        if (hash != null) {
            labels.put(PoolOperator.TEMPLATE_LABEL, hash);
        }
        api.put("workspace", name, labels, body);
    }

    private List<String> ids(String pool) {
        return api.store.values().stream()
                .filter(r ->
                        r.type().equals("workspace") && pool.equals(r.labels().get("pool")))
                .map(Resource::id)
                .sorted()
                .toList();
    }

    private List<String> phases(String pool) {
        return api.store.values().stream()
                .filter(r ->
                        r.type().equals("workspace") && pool.equals(r.labels().get("pool")))
                .map(r -> r.body().path("phase").asString())
                .sorted()
                .toList();
    }

    private Set<String> hashes(String pool) {
        Set<String> out = new TreeSet<>();
        api.store.values().stream()
                .filter(r ->
                        r.type().equals("workspace") && pool.equals(r.labels().get("pool")))
                .forEach(r -> out.add(r.labels().getOrDefault(PoolOperator.TEMPLATE_LABEL, "")));
        return out;
    }

    private String phase(String id) {
        return api.store.get("workspace/root/" + id).body().path("phase").asString();
    }
}
