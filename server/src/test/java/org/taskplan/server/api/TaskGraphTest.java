package org.taskplan.server.api;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.taskplan.server.api.TaskGraph.Direction;
import org.taskplan.server.api.TaskGraph.Options;
import org.taskplan.server.core.ApiExceptions.InvalidException;
import org.taskplan.server.core.Resource;
import org.taskplan.server.operators.ready.DagIndex;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

class TaskGraphTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final Instant T0 = Instant.parse("2026-12-22T10:00:00Z");
    private static final Instant NOW = T0.plus(Duration.ofHours(1));
    private static final String PLAN = "graph";
    private static final String SUB = "graph.sub";
    private static final String OTHER = "other";

    private final DagIndex index = new DagIndex();

    @BeforeEach
    void setUp() {
        // a chain A <- B <- C (B is blocked by A, C by B), plus a child E of B in the sub-plan
        task("A", PLAN, "unstarted", null);
        task("B", PLAN, "unstarted", null, "A");
        task("C", PLAN, "unstarted", null, "B");
        task("D", PLAN, "completed", null, "A");
        task("E", SUB, "unstarted", "B");
        task("X", OTHER, "unstarted", null);
    }

    private TaskGraph graph(int cap) {
        return new TaskGraph(index, resource -> true, NOW, cap);
    }

    private ObjectNode document(String root, String depth, String direction, String include) {
        Options options = Options.parse(depth, direction, include);
        DagIndex.TaskNode rootNode = root == null ? null : index.task(root).orElseThrow();
        return graph(TaskGraph.MAX_NODES).document(PLAN, rootNode, options);
    }

    private static Set<String> ids(JsonNode doc) {
        Set<String> out = new HashSet<>();
        doc.get("nodes").forEach(node -> out.add(node.get("id").stringValue()));
        return out;
    }

    @Test
    void containerIsThePlanSubtreeWithoutClosedTasksOrSiblingPlans() {
        JsonNode doc = document(null, null, null, null);
        assertThat(ids(doc)).containsExactlyInAnyOrder("A", "B", "C", "E");
        assertThat(doc.get("root").isNull()).isTrue();
        assertThat(doc.get("truncated").asBoolean()).isFalse();
    }

    @Test
    void includeClosedListsCompletedTasks() {
        assertThat(ids(document(null, null, null, "closed"))).containsExactlyInAnyOrder("A", "B", "C", "D", "E");
    }

    @Test
    void upFollowsPredecessorsAndDownFollowsDependants() {
        assertThat(ids(document("B", null, "up", null))).containsExactlyInAnyOrder("B", "A");
        assertThat(ids(document("B", null, "down", null))).containsExactlyInAnyOrder("B", "C", "E");
        assertThat(ids(document("B", null, "both", null))).containsExactlyInAnyOrder("A", "B", "C", "E");
    }

    @Test
    void depthLimitsTheWalkFromTheRoot() {
        assertThat(ids(document("A", "1", "down", null))).containsExactlyInAnyOrder("A", "B");
        assertThat(ids(document("A", "2", "down", null))).containsExactlyInAnyOrder("A", "B", "C", "E");
        assertThat(ids(document("C", "1", "up", null))).containsExactlyInAnyOrder("C", "B");
    }

    @Test
    void closedTasksAreLeftOutUnlessIncluded() {
        assertThat(ids(document("A", null, "down", null))).doesNotContain("D");
        assertThat(ids(document("A", null, "down", "closed"))).contains("D");
    }

    @Test
    void edgesAreInducedAndTyped() {
        JsonNode doc = document("A", null, "down", null);
        Set<String> edges = new HashSet<>();
        doc.get("edges")
                .forEach(edge -> edges.add(edge.get("from").stringValue() + ">"
                        + edge.get("to").stringValue() + ":" + edge.get("kind").stringValue()));
        assertThat(edges).containsExactlyInAnyOrder("A>B:blocks", "B>C:blocks", "B>E:parent");
    }

    @Test
    void nodeCapTruncatesTheGraph() {
        ObjectNode doc = graph(2).document(PLAN, null, Options.parse(null, null, null));
        assertThat(doc.get("nodes")).hasSize(2);
        assertThat(doc.get("truncated").asBoolean()).isTrue();
        // every edge refers to a listed node
        Set<String> listed = ids(doc);
        doc.get("edges").forEach(edge -> {
            assertThat(listed)
                    .contains(edge.get("from").stringValue(), edge.get("to").stringValue());
        });
    }

    @Test
    void nodeCarriesReadyAndClaimedInformation() {
        Resource lease = lease("B", NOW.plus(Duration.ofMinutes(10)));
        index.putLease(lease);
        index.putLease(lease("C", NOW.minus(Duration.ofMinutes(1))));

        JsonNode doc = document("A", null, "down", null);
        Map<String, JsonNode> byId = byId(doc);

        assertThat(byId.get("A").get("ready").asBoolean()).isTrue();
        assertThat(byId.get("A").get("claimed").isNull()).isTrue();
        assertThat(byId.get("B").get("ready").asBoolean()).isFalse();
        assertThat(byId.get("B").get("claimed").get("holder").stringValue()).isEqualTo("agent");
        assertThat(byId.get("B").get("claimed").get("expireTime").stringValue())
                .isEqualTo(NOW.plus(Duration.ofMinutes(10)).toString());
        assertThat(byId.get("B").get("plan").stringValue()).isEqualTo(PLAN);
        assertThat(byId.get("E").get("plan").stringValue()).isEqualTo(SUB);
        // C is blocked by B, and its lease is expired, so it has no live claim
        assertThat(byId.get("C").get("claimed").isNull()).isTrue();
    }

    @Test
    void scopeIsTheSubtreeAndTheAncestorsOfThePlan() {
        assertThat(TaskGraph.inScope(OTHER, PLAN)).isFalse();
        assertThat(TaskGraph.inScope(SUB, PLAN)).isTrue();
        assertThat(TaskGraph.inScope(PLAN, SUB)).isTrue();
    }

    @Test
    void unknownParametersAreRejected() {
        assertThatInvalid(() -> Options.parse("0", null, null));
        assertThatInvalid(() -> Options.parse("x", null, null));
        assertThatInvalid(() -> Options.parse(null, "sideways", null));
        assertThatInvalid(() -> Options.parse(null, null, "all"));
        assertThat(Options.parse("all", "both", "closed"))
                .isEqualTo(new Options(Options.UNLIMITED, Direction.BOTH, true));
    }

    private static void assertThatInvalid(Runnable call) {
        org.assertj.core.api.Assertions.assertThatThrownBy(call::run).isInstanceOf(InvalidException.class);
    }

    private Map<String, JsonNode> byId(JsonNode doc) {
        Map<String, JsonNode> out = new HashMap<>();
        doc.get("nodes").forEach(node -> out.put(node.get("id").stringValue(), node));
        return out;
    }

    private void task(String id, String plan, String status, String parent, String... blockedBy) {
        ObjectNode body =
                JSON.createObjectNode().put("title", "t-" + id).put("spec", "s").put("status", status);
        body.put("priority", 2);
        body.put("kind", "feature");
        if (parent != null) {
            body.put("parent", parent);
        }
        var array = body.putArray("blockedBy");
        for (String blocker : blockedBy) {
            array.add(blocker);
        }
        index.putTask(new Resource("task", plan, id, 1, T0, T0, "u", "u", Map.of(), null, body));
    }

    private static Resource lease(String taskId, Instant expireTime) {
        ObjectNode body = JSON.createObjectNode().put("resourceType", "task").put("holder", "agent");
        return new Resource("lease", PLAN, taskId, 1, T0, T0, "u", "u", Map.of(), expireTime, body);
    }
}
