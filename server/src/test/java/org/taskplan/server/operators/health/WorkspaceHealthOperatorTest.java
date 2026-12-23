package org.taskplan.server.operators.health;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.taskplan.server.core.ApiExceptions.NotFoundException;
import org.taskplan.server.core.ListResult;
import org.taskplan.server.core.Resource;
import org.taskplan.server.core.ResourceKey;
import org.taskplan.server.operators.client.ApiClient;
import org.taskplan.server.watch.WatchItem;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

class WorkspaceHealthOperatorTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final Instant NOW = Instant.parse("2026-12-22T10:00:00Z");
    private static final Instant LONG_AGO = NOW.minus(Duration.ofHours(1));

    private final FakeApi api = new FakeApi();
    private final WorkspaceHealthOperator operator =
            new WorkspaceHealthOperator(api, Clock.fixed(NOW, ZoneOffset.UTC), null, Duration.ofSeconds(5));

    @Test
    void aLeasedWorkspaceIsLeftAlone() {
        workspace("ws", "idle", LONG_AGO);
        lease("ws", "workspace");

        operator.runCycle();

        assertThat(text("workspace", "ws", "phase")).isEqualTo("idle");
    }

    @Test
    void aRecentlyWrittenWorkspaceWithoutLeaseIsGivenTimeToTakeOne() {
        workspace("ws", "provisioning", NOW.minusSeconds(5));

        operator.runCycle();

        assertThat(text("workspace", "ws", "phase")).isEqualTo("provisioning");
    }

    @Test
    void aLeaseSeenThenExpiredBreaksTheWorkspaceWithoutWaiting() {
        workspace("ws", "idle", NOW);
        lease("ws", "workspace");
        operator.runCycle();

        api.store.remove("lease/ws");
        operator.runCycle();

        assertThat(text("workspace", "ws", "phase")).isEqualTo("broken");
    }

    @Test
    void aLostRunnerFailsItsRunsAndRequeuesItsTasks() {
        workspace("ws", "busy", LONG_AGO);
        task("t", "started", "ws");
        lease("t", "task");
        run("2026-12-22:1", "t", "running", null, null);

        operator.runCycle();

        assertThat(text("workspace", "ws", "phase")).isEqualTo("broken");
        assertThat(text("taskrun", "2026-12-22:1", "phase")).isEqualTo("failed");
        assertThat(text("taskrun", "2026-12-22:1", "reason")).isEqualTo("stuck");
        assertThat(text("taskrun", "2026-12-22:1", "endTime")).isEqualTo(NOW.toString());
        assertThat(text("task", "t", "status")).isEqualTo("unstarted");
        assertThat(api.store.get("task/t").body().path("workspace").isString()).isFalse();
        assertThat(api.store).doesNotContainKey("lease/t");
    }

    @Test
    void aDrainingWorkspaceOfAStoppedRunnerStaysDraining() {
        workspace("ws", "draining", LONG_AGO);

        operator.runCycle();

        assertThat(text("workspace", "ws", "phase")).isEqualTo("draining");
    }

    @Test
    void threeConsecutiveFailuresBreakTheWorkspaceOnce() {
        workspace("ws", "idle", NOW);
        lease("ws", "workspace");
        task("t", "unstarted", "ws");
        for (int i = 1; i <= 3; i++) {
            run("2026-12-22:" + i, "t", "failed", "error", NOW.minusSeconds(100 - i));
        }

        operator.runCycle();

        assertThat(text("workspace", "ws", "phase")).isEqualTo("broken");
        assertThat(api.store.get("workspace/ws").labels())
                .containsEntry(WorkspaceHealthOperator.FAILURES_LABEL, "2026-12-22:3");
        assertThat(api.store.get("task/t").body().path("workspace").isString()).isFalse();

        // reprovisioned: the failures already counted do not break it again
        api.patch(
                new ResourceKey("workspace", "root", "ws"),
                JSON.createObjectNode().put("phase", "idle"),
                null);
        operator.runCycle();

        assertThat(text("workspace", "ws", "phase")).isEqualTo("idle");
    }

    @Test
    void aSuccessBetweenFailuresKeepsTheWorkspace() {
        workspace("ws", "idle", NOW);
        lease("ws", "workspace");
        run("2026-12-22:1", "t", "failed", "error", NOW.minusSeconds(40));
        run("2026-12-22:2", "t", "failed", "error", NOW.minusSeconds(30));
        run("2026-12-22:3", "t", "succeeded", null, NOW.minusSeconds(20));
        run("2026-12-22:4", "t", "failed", "error", NOW.minusSeconds(10));

        operator.runCycle();

        assertThat(text("workspace", "ws", "phase")).isEqualTo("idle");
    }

    @Test
    void aTaskWithoutStatusIsOpenAndUnboundFromALostWorkspace() {
        workspace("ws", "busy", LONG_AGO);
        api.put("task", "bound", NOW, JSON.createObjectNode().put("workspace", "ws"));
        api.put("task", "pulled", NOW, JSON.createObjectNode());
        run("2026-12-22:1", "pulled", "running", null, null);
        lease("pulled", "task");

        operator.runCycle();

        assertThat(api.store.get("task/bound").body().has("workspace")).isFalse();
        assertThat(api.store.get("task/bound").body().has("status")).isFalse();
        assertThat(api.store).doesNotContainKey("lease/pulled");
    }

    @Test
    void aRunWithoutPhaseIsNotActive() {
        workspace("ws", "busy", LONG_AGO);
        api.put(
                "taskrun",
                "2026-12-22:1",
                NOW,
                JSON.createObjectNode().put("task", "t").put("workspace", "ws"));

        operator.runCycle();

        assertThat(text("workspace", "ws", "phase")).isEqualTo("broken");
        assertThat(api.store.get("taskrun/2026-12-22:1").body().has("phase")).isFalse();
    }

    private void workspace(String id, String phase, Instant written) {
        api.put("workspace", id, written, JSON.createObjectNode().put("phase", phase));
    }

    private void lease(String id, String resourceType) {
        api.put("lease", id, NOW, JSON.createObjectNode().put("resourceType", resourceType));
    }

    private void task(String id, String status, String workspace) {
        api.put("task", id, NOW, JSON.createObjectNode().put("status", status).put("workspace", workspace));
    }

    private void run(String id, String task, String phase, String reason, Instant end) {
        ObjectNode body =
                JSON.createObjectNode().put("task", task).put("workspace", "ws").put("phase", phase);
        if (reason != null) {
            body.put("reason", reason);
        }
        if (end != null) {
            body.put("endTime", end.toString());
        }
        api.put("taskrun", id, NOW, body);
    }

    private String text(String type, String id, String field) {
        return api.store.get(type + "/" + id).body().path(field).asString();
    }

    /** An in-memory store with merge-patch of top-level fields and labels, and delete. */
    private static final class FakeApi implements ApiClient {
        final Map<String, Resource> store = new LinkedHashMap<>();
        private long revision = 1;

        void put(String type, String id, Instant written, ObjectNode body) {
            store.put(
                    type + "/" + id,
                    new Resource(type, "root", id, revision++, written, written, "u", "u", Map.of(), null, body));
        }

        @Override
        public Resource get(ResourceKey key) {
            return store.get(key.type() + "/" + key.id());
        }

        @Override
        public ListResult list(ListOptions options) {
            List<Resource> items = store.values().stream()
                    .filter(r -> r.type().equals(options.type()))
                    .toList();
            return new ListResult(items, revision, null);
        }

        @Override
        public Resource patch(ResourceKey key, ObjectNode patch, Long expectedVersion) {
            Resource current = get(key);
            ObjectNode body = current.body().deepCopy();
            Map<String, String> labels = new HashMap<>(current.labels());
            patch.properties().forEach(e -> {
                if (e.getKey().equals("labels")) {
                    e.getValue()
                            .properties()
                            .forEach(l -> labels.put(l.getKey(), l.getValue().asString()));
                } else if (e.getValue().isNull()) {
                    body.remove(e.getKey());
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
                    "u",
                    "u",
                    labels,
                    null,
                    body);
            store.put(key.type() + "/" + key.id(), next);
            return next;
        }

        @Override
        public Resource delete(ResourceKey key, Long expectedVersion) {
            Resource removed = store.remove(key.type() + "/" + key.id());
            if (removed == null) {
                throw new NotFoundException("absent", key.toString());
            }
            return removed;
        }

        @Override
        public Resource create(String plan, String type, ObjectNode body) {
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
}
