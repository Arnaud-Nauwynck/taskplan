package org.taskplan.server.operators.scheduler;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.taskplan.server.core.ApiExceptions.VersionConflictException;
import org.taskplan.server.core.ListResult;
import org.taskplan.server.core.Resource;
import org.taskplan.server.core.ResourceKey;
import org.taskplan.server.operators.client.ApiClient;
import org.taskplan.server.operators.client.ApiClient.ListOptions;
import org.taskplan.server.operators.scheduler.SchedulerRules.Reason;
import org.taskplan.server.operators.scheduler.SchedulerRules.TaskView;
import org.taskplan.server.operators.scheduler.SchedulerRules.WorkspaceView;
import org.taskplan.server.watch.WatchItem;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

class SchedulerOperatorTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final Instant NOW = Instant.parse("2026-12-22T10:00:00Z");
    private static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);

    /** An in-memory store with the write semantics the scheduler relies on: merge-patch and compare-and-set. */
    static final class FakeApi implements ApiClient {
        final Map<String, Resource> store = new HashMap<>();
        long revision = 1;

        void put(String type, String id, Map<String, String> labels, ObjectNode body) {
            put("root", type, id, labels, body);
        }

        void put(String plan, String type, String id, Map<String, String> labels, ObjectNode body) {
            store.put(
                    type + "/" + plan + "/" + id,
                    new Resource(type, plan, id, revision++, NOW, NOW, "u", "u", labels, null, body));
        }

        Resource get(String type, String id) {
            return get("root", type, id);
        }

        Resource get(String plan, String type, String id) {
            return store.get(type + "/" + plan + "/" + id);
        }

        @Override
        public Resource get(ResourceKey key) {
            return get(key.plan(), key.type(), key.id());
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
                    current.createdTime(),
                    NOW,
                    current.createdBy(),
                    current.updatedBy(),
                    labels,
                    null,
                    body);
            store.put(key.type() + "/" + key.plan() + "/" + key.id(), next);
            return next;
        }

        @Override
        public Resource create(String plan, String type, ObjectNode body) {
            String id = "c" + revision;
            put(plan, type, id, Map.of(), body);
            return get(plan, type, id);
        }

        @Override
        public Resource delete(ResourceKey key, Long expectedVersion) {
            throw new UnsupportedOperationException();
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

    private static ObjectNode body() {
        return JSON.createObjectNode();
    }

    private static ObjectNode workspaceBody(String host, String phase) {
        ObjectNode b = body().put("host", host)
                .put("path", "/p")
                .put("repository", "repo")
                .put("baseRef", "main")
                .put("phase", phase)
                .put("lastHeartbeatTime", "2026-12-22T09:59:00Z");
        b.putArray("executors").add("shell");
        return b;
    }

    private static void workspace(FakeApi api, String id, String host, Map<String, String> labels, String phase) {
        api.put("workspace", id, labels, workspaceBody(host, phase));
    }

    /** Marks a workspace as deleted while its finalizer is still on it. */
    private static void deleting(FakeApi api, String id) {
        Resource ws = api.get("workspace", id);
        api.store.put(
                "workspace/root/" + id,
                new Resource(
                        ws.type(),
                        ws.plan(),
                        ws.id(),
                        ws.version(),
                        NOW,
                        NOW,
                        "u",
                        "u",
                        ws.labels(),
                        null,
                        ws.body(),
                        List.of(),
                        List.of("runner.taskplan/cleanup"),
                        NOW));
    }

    private static void task(FakeApi api, String id, int priority, Map<String, String> selector) {
        ObjectNode b = body().put("title", id)
                .put("spec", "s")
                .put("shellCommand", "true")
                .put("status", "unstarted")
                .put("priority", priority);
        ObjectNode sel = b.putObject("workspaceSelector");
        selector.forEach(sel::put);
        Map<String, String> labels = Map.of("ready", "true");
        api.put("task", id, labels, b);
    }

    private static SchedulerOperator operator(FakeApi api) {
        return new SchedulerOperator(api, CLOCK, null, Duration.ofSeconds(5));
    }

    @Test
    void aTaskWithoutAShellCommandIsNotBound() {
        FakeApi api = new FakeApi();
        workspace(api, "ws-1", "h1", Map.of("pool", "web"), "idle");
        ObjectNode b = body().put("title", "t").put("spec", "s").put("status", "unstarted");
        b.putObject("workspaceSelector").put("pool", "web");
        api.put("task", "t", Map.of("ready", "true"), b);

        assertThat(operator(api).runCycle()).isZero();
        assertThat(api.get("task", "t").body().has("workspace")).isFalse();
        assertThat(api.get("task", "t").labels())
                .containsEntry(SchedulerRules.PENDING_LABEL, "pending")
                .containsEntry(SchedulerRules.REASON_LABEL, Reason.NO_SHELL_COMMAND.wire());

        // the labels are written once: a later cycle leaves the task untouched
        long version = api.get("task", "t").version();
        operator(api).runCycle();
        assertThat(api.get("task", "t").version()).isEqualTo(version);

        api.patch(ResourceKey.of(api.get("task", "t")), body().put("shellCommand", "true"), null);

        assertThat(operator(api).runCycle()).isEqualTo(1);
        assertThat(api.get("task", "t").labels())
                .doesNotContainKeys(SchedulerRules.PENDING_LABEL, SchedulerRules.REASON_LABEL);
    }

    @Test
    void theMissingCommandReasonIsDroppedDuringBackoffOnceTheCommandIsSet() {
        FakeApi api = new FakeApi();
        workspace(api, "ws-1", "h1", Map.of("pool", "web"), "idle");
        task(api, "t", 2, Map.of("pool", "web"));
        api.patch(ResourceKey.of(api.get("task", "t")), body().put("shellCommand", " "), null);
        api.put(
                "taskrun",
                "run-1",
                Map.of(),
                body().put("task", "t").put("phase", "failed").put("endTime", NOW.toString()));
        operator(api).runCycle();
        assertThat(api.get("task", "t").labels())
                .containsEntry(SchedulerRules.REASON_LABEL, Reason.NO_SHELL_COMMAND.wire());

        api.patch(ResourceKey.of(api.get("task", "t")), body().put("shellCommand", "true"), null);

        assertThat(operator(api).runCycle()).isZero();
        assertThat(api.get("task", "t").labels())
                .doesNotContainKeys(SchedulerRules.PENDING_LABEL, SchedulerRules.REASON_LABEL);
    }

    @Test
    void neverBindsATaskToAWorkspaceBeingDeleted() {
        FakeApi api = new FakeApi();
        workspace(api, "ws-1", "h1", Map.of("pool", "web"), "idle");
        deleting(api, "ws-1");
        task(api, "t", 1, Map.of("pool", "web"));

        assertThat(operator(api).runCycle()).isZero();
        assertThat(api.get("task", "t").body().has("workspace")).isFalse();
        assertThat(api.get("task", "t").labels())
                .containsEntry(SchedulerRules.REASON_LABEL, Reason.NO_MATCHING_WORKSPACE.wire());

        workspace(api, "ws-2", "h1", Map.of("pool", "web"), "idle");

        assertThat(operator(api).runCycle()).isEqualTo(1);
        assertThat(api.get("task", "t").body().path("workspace").asString()).isEqualTo("ws-2");
    }

    @Test
    void bindsTheHighestPriorityTaskAndNeverBindsOneIdleWorkspaceTwice() {
        FakeApi api = new FakeApi();
        workspace(api, "ws-1", "h1", Map.of("pool", "web"), "idle");
        task(api, "low", 3, Map.of("pool", "web"));
        task(api, "high", 0, Map.of("pool", "web"));

        int bound = operator(api).runCycle();

        assertThat(bound).isEqualTo(1);
        assertThat(api.get("task", "high").body().path("workspace").asString()).isEqualTo("ws-1");
        assertThat(api.get("task", "low").body().has("workspace")).isFalse();
        // the bound workspace is taken: the next cycle reports the waiting task as pending, not bound
        assertThat(operator(api).runCycle()).isZero();
        assertThat(api.get("task", "low").labels().get("schedulingReason")).isEqualTo("no-idle-workspace");
    }

    @Test
    void labelMismatchLeavesTaskPendingWithNoMatchingWorkspace() {
        FakeApi api = new FakeApi();
        workspace(api, "ws-1", "h1", Map.of("pool", "web"), "idle");
        task(api, "t", 2, Map.of("pool", "api"));

        operator(api).runCycle();

        Resource task = api.get("task", "t");
        assertThat(task.body().has("workspace")).isFalse();
        assertThat(task.labels())
                .containsEntry("scheduling", "pending")
                .containsEntry("schedulingReason", Reason.NO_MATCHING_WORKSPACE.wire());
    }

    @Test
    void pendingLabelIsClearedOnceTheTaskIsBound() {
        FakeApi api = new FakeApi();
        task(api, "t", 2, Map.of("pool", "web"));
        operator(api).runCycle();
        assertThat(api.get("task", "t").labels()).containsEntry("scheduling", "pending");

        workspace(api, "ws-1", "h1", Map.of("pool", "web"), "idle");
        operator(api).runCycle();

        assertThat(api.get("task", "t").body().path("workspace").asString()).isEqualTo("ws-1");
        assertThat(api.get("task", "t").labels()).doesNotContainKeys("scheduling", "schedulingReason");
    }

    @Test
    void everyPlanTreeIsScheduledWithItsOwnWorkspacesAndPools() {
        FakeApi api = new FakeApi();
        // the same ids in two trees; only the pool of "beta" is a pull pool
        for (String tree : List.of("alpha", "beta")) {
            api.put(tree, "workspace", "ws-1", Map.of("pool", "web"), workspaceBody("h1", "idle"));
            ObjectNode b = body().put("title", "t").put("shellCommand", "true").put("status", "unstarted");
            b.putObject("workspaceSelector").put("pool", "web");
            api.put(tree, "task", "t-" + tree, Map.of("ready", "true"), b);
        }
        api.put("beta", "workspace-pool", "web", Map.of(), body().put("mode", "pull"));

        assertThat(operator(api).runCycle()).isEqualTo(1);

        assertThat(api.get("alpha", "task", "t-alpha").body().path("workspace").asString())
                .isEqualTo("ws-1");
        assertThat(api.get("beta", "task", "t-beta").body().has("workspace")).isFalse();
    }

    @Test
    void onlyWorkspacesOfTheTaskPlanOrAnAncestorAreBound() {
        FakeApi api = new FakeApi();
        api.put("alpha.other", "workspace", "ws-sibling", Map.of("pool", "web"), workspaceBody("h1", "idle"));
        api.put("beta", "workspace", "ws-foreign", Map.of("pool", "web"), workspaceBody("h1", "idle"));
        ObjectNode b = body().put("title", "t").put("shellCommand", "true").put("status", "unstarted");
        b.putObject("workspaceSelector").put("pool", "web");
        api.put("alpha.web", "task", "t", Map.of("ready", "true"), b);

        assertThat(operator(api).runCycle()).isZero();
        assertThat(api.get("alpha.web", "task", "t").labels())
                .containsEntry("schedulingReason", Reason.NO_MATCHING_WORKSPACE.wire());

        api.put("alpha", "workspace", "ws-parent", Map.of("pool", "web"), workspaceBody("h1", "idle"));
        assertThat(operator(api).runCycle()).isEqualTo(1);
        assertThat(api.get("alpha.web", "task", "t").body().path("workspace").asString())
                .isEqualTo("ws-parent");
    }

    @Test
    void pathsMustBeCoveredByTheSparseCheckout() {
        FakeApi api = new FakeApi();
        ObjectNode sparse = workspaceBody("h1", "idle");
        sparse.putArray("sparsePaths").add("services/api");
        api.put("workspace", "ws-1", Map.of("pool", "web"), sparse);
        ObjectNode b = body().put("title", "t").put("shellCommand", "true").put("status", "unstarted");
        b.putObject("workspaceSelector").put("pool", "web");
        b.putArray("paths").add("services/web/app.ts");
        api.put("task", "t", Map.of("ready", "true"), b);

        operator(api).runCycle();

        assertThat(api.get("task", "t").labels()).containsEntry("schedulingReason", Reason.PATHS_NOT_COVERED.wire());
    }

    @Test
    void aShellCommandThatIsNotAStringIsNotBound() {
        FakeApi api = new FakeApi();
        workspace(api, "ws-1", "h1", Map.of("pool", "web"), "idle");
        ObjectNode number = body().put("title", "t").put("shellCommand", 42).put("status", "unstarted");
        ObjectNode bool = body().put("title", "t").put("shellCommand", true).put("status", "unstarted");
        for (ObjectNode b : List.of(number, bool)) {
            b.putObject("workspaceSelector").put("pool", "web");
        }
        api.put("task", "t-number", Map.of("ready", "true"), number);
        api.put("task", "t-bool", Map.of("ready", "true"), bool);

        assertThat(operator(api).runCycle()).isZero();
        assertThat(api.get("task", "t-number").body().has("workspace")).isFalse();
        assertThat(api.get("task", "t-bool").body().has("workspace")).isFalse();
    }

    @Test
    void anUnstartedBoundTaskWithoutShellCommandReleasesItsWorkspace() {
        FakeApi api = new FakeApi();
        workspace(api, "ws-1", "h1", Map.of("pool", "web"), "idle");
        ObjectNode stale = body().put("title", "t").put("status", "unstarted").put("workspace", "ws-1");
        stale.putObject("workspaceSelector").put("pool", "web");
        api.put("task", "stale", Map.of("ready", "true"), stale);
        task(api, "next", 2, Map.of("pool", "web"));

        // the released workspace is offered again in the same cycle
        assertThat(operator(api).runCycle()).isEqualTo(1);
        assertThat(api.get("task", "stale").body().path("workspace").isNull()).isTrue();
        assertThat(api.get("task", "next").body().path("workspace").asString()).isEqualTo("ws-1");
    }

    @Test
    void otherBindingsAreKept() {
        FakeApi api = new FakeApi();
        ObjectNode started = body().put("title", "t").put("status", "started").put("workspace", "ws-1");
        started.putObject("workspaceSelector").put("pool", "web");
        ObjectNode runnable = body().put("title", "t")
                .put("status", "unstarted")
                .put("shellCommand", "true")
                .put("workspace", "ws-2");
        runnable.putObject("workspaceSelector").put("pool", "web");
        ObjectNode noSelector =
                body().put("title", "t").put("status", "unstarted").put("workspace", "ws-3");
        api.put("task", "started", Map.of(), started);
        api.put("task", "runnable", Map.of(), runnable);
        api.put("task", "no-selector", Map.of(), noSelector);

        operator(api).runCycle();

        assertThat(api.get("task", "started").body().path("workspace").asString())
                .isEqualTo("ws-1");
        assertThat(api.get("task", "runnable").body().path("workspace").asString())
                .isEqualTo("ws-2");
        assertThat(api.get("task", "no-selector").body().path("workspace").asString())
                .isEqualTo("ws-3");
    }

    @Test
    void pullPoolsAreSkippedByTheScheduler() {
        FakeApi api = new FakeApi();
        api.put("workspace-pool", "pulled", Map.of(), body().put("mode", "pull"));
        workspace(api, "ws-1", "h1", Map.of("pool", "pulled"), "idle");
        task(api, "t", 2, Map.of("pool", "pulled"));

        assertThat(operator(api).runCycle()).isZero();
        assertThat(api.get("task", "t").body().has("workspace")).isFalse();
    }

    @Test
    void affinityWithTheParentWorkspaceWinsOverLoad() {
        FakeApi api = new FakeApi();
        workspace(api, "ws-a", "h1", Map.of("pool", "web"), "idle");
        workspace(api, "ws-b", "h2", Map.of("pool", "web"), "idle");
        api.put(
                "task",
                "parent",
                Map.of(),
                body().put("title", "p")
                        .put("spec", "s")
                        .put("status", "completed")
                        .put("workspace", "ws-b"));
        ObjectNode child = body().put("title", "c")
                .put("shellCommand", "true")
                .put("status", "unstarted")
                .put("parent", "parent");
        child.putObject("workspaceSelector").put("pool", "web");
        api.put("task", "child", Map.of("ready", "true"), child);

        operator(api).runCycle();

        assertThat(api.get("task", "child").body().path("workspace").asString()).isEqualTo("ws-b");
    }

    @Test
    void failedAttemptDelaysTheNextBindByBackoff() {
        FakeApi api = new FakeApi();
        workspace(api, "ws-1", "h1", Map.of("pool", "web"), "idle");
        task(api, "t", 2, Map.of("pool", "web"));
        // one failed run ended 30 seconds ago: the backoff is one minute
        api.put(
                "taskrun",
                "run-1",
                Map.of(),
                body().put("task", "t")
                        .put("phase", "failed")
                        .put("endTime", NOW.minusSeconds(30).toString()));

        assertThat(operator(api).runCycle()).isZero();
        assertThat(api.get("task", "t").body().has("workspace")).isFalse();

        // a minute later it is eligible again
        api.put(
                "taskrun",
                "run-1",
                Map.of(),
                body().put("task", "t")
                        .put("phase", "failed")
                        .put("endTime", NOW.minusSeconds(61).toString()));
        assertThat(operator(api).runCycle()).isEqualTo(1);
    }

    @Test
    void taskWithoutAttemptsLeftIsMarkedExhausted() {
        FakeApi api = new FakeApi();
        workspace(api, "ws-1", "h1", Map.of("pool", "web"), "idle");
        ObjectNode b = body().put("title", "t")
                .put("shellCommand", "true")
                .put("status", "unstarted")
                .put("maxAttempts", 2);
        b.putObject("workspaceSelector").put("pool", "web");
        api.put("task", "t", Map.of("ready", "true"), b);
        for (int i = 0; i < 2; i++) {
            api.put(
                    "taskrun",
                    "run-" + i,
                    Map.of(),
                    body().put("task", "t")
                            .put("phase", "failed")
                            .put("endTime", NOW.minus(Duration.ofHours(2)).toString()));
        }

        assertThat(operator(api).runCycle()).isZero();
        assertThat(api.get("task", "t").labels()).containsEntry("schedule", "exhausted");
        // a human gets a comment on the task, once
        assertThat(commentsOn(api, "t")).hasSize(1);
        assertThat(commentsOn(api, "t").get(0).body().path("body").asString()).contains("maxAttempts=2");

        assertThat(operator(api).runCycle()).isZero();
        assertThat(commentsOn(api, "t")).hasSize(1);
    }

    @Test
    void clearingTheExhaustedLabelGrantsAFreshSetOfAttempts() {
        FakeApi api = new FakeApi();
        workspace(api, "ws-1", "h1", Map.of("pool", "web"), "idle");
        ObjectNode b = body().put("title", "t")
                .put("shellCommand", "true")
                .put("status", "unstarted")
                .put("maxAttempts", 1);
        b.putObject("workspaceSelector").put("pool", "web");
        api.put("task", "t", Map.of("ready", "true"), b);
        failedRun(api, "run-1");
        assertThat(operator(api).runCycle()).isZero();
        assertThat(api.get("task", "t").labels()).containsEntry("schedule", "exhausted");

        ObjectNode clear = body();
        clear.putObject("labels").putNull("schedule");
        api.patch(ResourceKey.of(api.get("task", "t")), clear, null);

        assertThat(operator(api).runCycle()).isEqualTo(1);
        assertThat(api.get("task", "t").labels()).doesNotContainKey("schedule");

        // the retry fails too: exhausted again, counting only the failure since the label was cleared
        failedRun(api, "run-2");
        ObjectNode unbind = body();
        unbind.putNull("workspace");
        api.patch(ResourceKey.of(api.get("task", "t")), unbind, null);

        assertThat(operator(api).runCycle()).isZero();
        assertThat(api.get("task", "t").labels())
                .containsEntry("schedule", "exhausted")
                .containsEntry("scheduleForgivenFailures", "2");
        assertThat(commentsOn(api, "t"))
                .hasSize(2)
                .allSatisfy(c -> assertThat(c.body().path("body").asString()).contains("1 failed attempt(s)"));
    }

    private static void failedRun(FakeApi api, String id) {
        api.put(
                "taskrun",
                id,
                Map.of(),
                body().put("task", "t")
                        .put("phase", "failed")
                        .put("endTime", NOW.minus(Duration.ofHours(2)).toString()));
    }

    private static List<Resource> commentsOn(FakeApi api, String task) {
        return api.list(ListOptions.everyPlan("comment", 100, null)).items().stream()
                .filter(c -> task.equals(c.body().path("task").asString()))
                .toList();
    }

    @Test
    void rankingPrefersWarmThenLeastLoadedHostThenId() {
        TaskView task = new TaskView(
                new Resource("task", "root", "t", 1, NOW, NOW, "u", "u", Map.of(), null, body()),
                Map.of("pool", "web"),
                List.of(),
                null);
        WorkspaceView cold =
                new WorkspaceView("ws-cold", "h1", "idle", Map.of("pool", "web"), List.of(), 0, false, false);
        WorkspaceView warm =
                new WorkspaceView("ws-warm", "h2", "idle", Map.of("pool", "web"), List.of(), 2, false, false);
        var context = new SchedulerRules.Context(Map.of(), Map.of("h2", 3));

        // warm beats cold even on a loaded host: warm adds 20, three busy workspaces cost 15
        var ranked = SchedulerRules.rank(
                task, List.of(cold, warm), context, SchedulerRules.DEFAULT_FILTERS, SchedulerRules.DEFAULT_SCORERS);
        assertThat(ranked).extracting(WorkspaceView::id).containsExactly("ws-warm", "ws-cold");
    }

    @Test
    void backoffDoublesAndIsCapped() {
        assertThat(SchedulerRules.notBefore(1, NOW)).isEqualTo(NOW.plus(Duration.ofMinutes(1)));
        assertThat(SchedulerRules.notBefore(2, NOW)).isEqualTo(NOW.plus(Duration.ofMinutes(2)));
        assertThat(SchedulerRules.notBefore(3, NOW)).isEqualTo(NOW.plus(Duration.ofMinutes(4)));
        assertThat(SchedulerRules.notBefore(10, NOW)).isEqualTo(NOW.plus(Duration.ofHours(1)));
    }
}
