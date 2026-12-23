package org.taskplan.server.admission.builtin;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.taskplan.server.admission.AdmissionRequest;
import org.taskplan.server.admission.AdmissionResponse;
import org.taskplan.server.core.ErrorCode;
import org.taskplan.server.core.Resource;
import org.taskplan.server.core.ResourceStore;
import org.taskplan.server.store.memory.InMemoryResourceStore;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/** The {@code dag-cycle-check} built-in hook (decision taskplan-hde.6): blockedBy and parent edges may not close a cycle. */
class DagCycleCheckHookTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final Instant T0 = Instant.parse("2026-12-22T00:00:00Z");
    private static final String PLAN = "proj";

    private final ResourceStore store = new InMemoryResourceStore(Clock.systemUTC());
    private final DagCycleCheckHook hook = new DagCycleCheckHook(store);

    /** Stores a task with the given {@code blockedBy} list and optional parent. */
    private void indexTask(String id, String parent, String... blockedBy) {
        ObjectNode body =
                JSON.createObjectNode().put("title", "t").put("spec", "s").put("status", "unstarted");
        if (parent != null) {
            body.put("parent", parent);
        }
        var array = body.putArray("blockedBy");
        for (String blocker : blockedBy) {
            array.add(blocker);
        }
        store.create(new Resource("task", PLAN, id, 1, T0, T0, "u", "u", Map.of(), null, body));
    }

    /** A wire-form task with the given {@code blockedBy} list and optional parent. */
    private static ObjectNode task(String parent, String... blockedBy) {
        ObjectNode body =
                JSON.createObjectNode().put("title", "t").put("spec", "s").put("status", "unstarted");
        if (parent != null) {
            body.put("parent", parent);
        }
        var array = body.putArray("blockedBy");
        for (String blocker : blockedBy) {
            array.add(blocker);
        }
        return body;
    }

    private AdmissionResponse patch(String id, ObjectNode object, ObjectNode old) {
        return hook.review(
                new AdmissionRequest("uid", AdmissionRequest.Verb.PATCH, "task", PLAN, id, "u", object, old, false));
    }

    private AdmissionResponse create(String id, ObjectNode object) {
        return hook.review(
                new AdmissionRequest("uid", AdmissionRequest.Verb.CREATE, "task", PLAN, id, "u", object, null, false));
    }

    private static String id(int n) {
        return "2026-12-22:" + n;
    }

    @Test
    void directCycleIsRejectedWithItsPath() {
        indexTask("a", null);
        indexTask("b", null, "a"); // b is blocked by a

        AdmissionResponse response = patch("a", task(null, "b"), task(null));

        assertRejectedCycle(response, "a -> b -> a");
    }

    @Test
    void transitiveCycleIsRejectedWithItsPath() {
        indexTask("b", null, "c"); // b blocked by c
        indexTask("c", null, "d"); // c blocked by d

        AdmissionResponse response = create("d", task(null, "b"));

        assertRejectedCycle(response, "d -> b -> c -> d");
    }

    @Test
    void selfBlockingIsRejected() {
        indexTask("a", null);

        AdmissionResponse response = patch("a", task(null, "a"), task(null));

        assertRejectedCycle(response, "a -> a");
    }

    @Test
    void parentCycleIsRejectedWithItsPath() {
        indexTask("a", null);
        indexTask("b", "a"); // b's parent is a

        AdmissionResponse response = patch("a", task("b"), task(null));

        assertRejectedCycle(response, "a -> b -> a");
        assertThat(response.message()).contains("'parent'");
    }

    @Test
    void parentChainCycleThroughSeveralLevelsIsRejected() {
        indexTask("a", null);
        indexTask("b", "c");
        indexTask("c", "a");

        AdmissionResponse response = patch("a", task("b"), task(null));

        assertRejectedCycle(response, "a -> b -> c -> a");
    }

    @Test
    void parentSelfReferenceIsRejected() {
        indexTask("a", null);

        AdmissionResponse response = patch("a", task("a"), task(null));

        assertRejectedCycle(response, "a -> a");
    }

    @Test
    void legitDependencyIsAccepted() {
        indexTask("a", null);
        indexTask("b", null);

        assertThat(patch("a", task(null, "b"), task(null)).allowed()).isTrue();
    }

    @Test
    void legitParentIsAccepted() {
        indexTask("a", null);
        indexTask("b", "a");

        assertThat(create("c", task("b")).allowed()).isTrue();
    }

    @Test
    void existingEdgeIsNotRecheckedByAnUnrelatedWrite() {
        // a pre-existing cycle (left by an index race) must not block an unrelated edit such as a title change
        indexTask("a", null, "b");
        indexTask("b", null, "a");
        ObjectNode retitled = task(null, "b");
        retitled.put("title", "renamed");

        assertThat(patch("a", retitled, task(null, "b")).allowed()).isTrue();
    }

    @Test
    void unchangedParentIsNotRecheckedByAnUnrelatedWrite() {
        indexTask("a", null);
        indexTask("b", "a");
        indexTask("c", "b"); // a legal chain, so the existing parent of c is not a new edge
        ObjectNode retitled = task("b");
        retitled.put("title", "renamed");

        assertThat(patch("c", retitled, task("b")).allowed()).isTrue();
    }

    @Test
    void writesToOtherTypesAreNotChecked() {
        ObjectNode comment = task(null, "x");
        AdmissionRequest request = new AdmissionRequest(
                "uid", AdmissionRequest.Verb.CREATE, "comment", PLAN, "c1", "u", comment, null, false);

        assertThat(hook.review(request).allowed()).isTrue();
    }

    @Test
    void deleteHasNoObjectToCheck() {
        AdmissionRequest request = new AdmissionRequest(
                "uid", AdmissionRequest.Verb.DELETE, "task", PLAN, "a", "u", null, task(null), false);

        assertThat(hook.review(request).allowed()).isTrue();
    }

    @Test
    void legitDagOfAThousandNodesIsAcceptedQuickly() {
        // a chain 0 <- 1 <- ... <- 999: node i is blocked by node i+1, the last one blocks nothing
        int size = 1000;
        for (int i = 0; i + 1 < size; i++) {
            indexTask(id(i), null, id(i + 1));
        }
        indexTask(id(size - 1), null);
        // a new task blocked by the head of the chain: the walk explores the whole chain and finds no cycle
        String newTask = "2026-12-23:1";
        ObjectNode object = task(null, id(0));
        assertThat(create(newTask, object).allowed()).isTrue();

        // the best of the runs after a warm-up: an average also measures the JIT and the load of the host
        long best = Long.MAX_VALUE;
        for (int run = 0; run < 40; run++) {
            long start = System.nanoTime();
            assertThat(create(newTask, object).allowed()).isTrue();
            long elapsed = System.nanoTime() - start;
            if (run >= 20) {
                best = Math.min(best, elapsed);
            }
        }
        assertThat(Duration.ofNanos(best)).isLessThan(Duration.ofMillis(20));
    }

    private static void assertRejectedCycle(AdmissionResponse response, String path) {
        assertThat(response.allowed()).isFalse();
        assertThat(response.code()).isEqualTo(422);
        assertThat(response.error()).isEqualTo(ErrorCode.CYCLE);
        assertThat(response.message()).contains("cycle").contains(path);
    }
}
