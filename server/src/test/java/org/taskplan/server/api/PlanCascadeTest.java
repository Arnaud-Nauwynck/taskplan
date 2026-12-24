package org.taskplan.server.api;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.net.http.HttpResponse;
import java.util.function.Predicate;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import org.springframework.test.annotation.DirtiesContext;

/**
 * Cascading plan delete (PRD.md, Garbage collection: plan deletion). The plan becomes terminating, creates in its subtree are
 * refused, and the garbage collector empties the subtree deepest plans first, then removes the plans.
 *
 * <p>Runs in a context of its own, like {@link GarbageCollectionTest}, so the collector's role survives other tests' cleanup.
 */
@SpringBootTest(webEnvironment = WebEnvironment.RANDOM_PORT)
@DirtiesContext(classMode = DirtiesContext.ClassMode.BEFORE_CLASS)
class PlanCascadeTest extends HttpApiTest {

    private static final String FINALIZER = "test.taskplan/hold";

    @BeforeEach
    void setUp() throws IOException, InterruptedException {
        ensurePlan("pc"); // the top of the tree the tests build under
    }

    /** Polls {@code path} until {@code condition} holds on its status code, or fails after a few seconds. */
    private HttpResponse<String> awaitStatus(String path, Predicate<Integer> condition)
            throws IOException, InterruptedException {
        HttpResponse<String> last = null;
        for (int i = 0; i < 100; i++) {
            last = send("GET", path, null, null, null);
            if (condition.test(last.statusCode())) {
                return last;
            }
            Thread.sleep(100);
        }
        throw new AssertionError("condition not reached for " + path + ", last status " + last.statusCode());
    }

    @Test
    void cascadeEmptiesTheSubtreeAndRemovesEveryPlan() throws IOException, InterruptedException {
        ensurePlan("pc.a");
        ensurePlan("pc.a.b");
        String inParent = createDay("pc.a", "task", "{\"title\":\"t\",\"spec\":\"s\"}");
        String inChild = createDay("pc.a.b", "task", "{\"title\":\"t\",\"spec\":\"s\"}");

        HttpResponse<String> cascade = send("DELETE", "/api/v1/plans/pc.a?cascade=true", null, null, null);
        assertThat(cascade.statusCode()).as(cascade.body()).isEqualTo(202);
        assertThat(JSON.readTree(cascade.body()).get("deletionTime")).isNotNull();

        awaitStatus("/api/v1/plans/pc.a", status -> status == 404);
        awaitStatus("/api/v1/plans/pc.a.b", status -> status == 404);
        awaitStatus("/api/v1/plans/pc.a/task/" + inParent, status -> status == 404);
        awaitStatus("/api/v1/plans/pc.a.b/task/" + inChild, status -> status == 404);
    }

    @Test
    void cascadeWaitsForTheFinalizersOfASubPlan() throws IOException, InterruptedException {
        ensurePlan("pc.f");
        HttpResponse<String> held = send(
                "POST", "/api/v1/plans", JSON_TYPE, null, "{\"id\":\"pc.f.g\",\"finalizers\":[\"" + FINALIZER + "\"]}");
        assertThat(held.statusCode()).as(held.body()).isEqualTo(201);
        assertThat(send("DELETE", "/api/v1/plans/pc.f?cascade=true", null, null, null)
                        .statusCode())
                .isEqualTo(202);

        HttpResponse<String> marked = null;
        for (int i = 0; i < 100; i++) {
            marked = send("GET", "/api/v1/plans/pc.f.g", null, null, null);
            if (marked.body().contains("deletionTime")) {
                break;
            }
            Thread.sleep(100);
        }
        assertThat(marked.body()).contains("deletionTime");

        String etag = marked.headers().firstValue("ETag").orElseThrow();
        HttpResponse<String> cleared = send("PATCH", "/api/v1/plans/pc.f.g", PATCH_TYPE, etag, "{\"finalizers\":[]}");
        assertThat(cleared.statusCode()).as(cleared.body()).isEqualTo(200);
        awaitStatus("/api/v1/plans/pc.f", status -> status == 404);
    }

    @Test
    void terminatingPlanRefusesCreatesUntilItsSubtreeIsGone() throws IOException, InterruptedException {
        ensurePlan("pc.c");
        ensurePlan("pc.c.d");
        // A finalizer keeps the child's task around, so the subtree stays terminating long enough to observe it.
        createDay("pc.c.d", "task", "{\"title\":\"t\",\"spec\":\"s\",\"finalizers\":[\"" + FINALIZER + "\"]}");

        HttpResponse<String> cascade = send("DELETE", "/api/v1/plans/pc.c?cascade=true", null, null, null);
        assertThat(cascade.statusCode()).as(cascade.body()).isEqualTo(202);

        // The held task is marked deleting by the collector; only then is the subtree fully terminating.
        HttpResponse<String> held = null;
        for (int i = 0; i < 100; i++) {
            held = send("GET", "/api/v1/plans/pc.c.d/task", null, null, null);
            if (held.body().contains("deletionTime")) {
                break;
            }
            Thread.sleep(100);
        }
        assertThat(held.body()).contains("deletionTime");

        HttpResponse<String> create =
                send("POST", "/api/v1/plans/pc.c/task", JSON_TYPE, null, "{\"title\":\"t\",\"spec\":\"s\"}");
        assertThat(create.statusCode()).as(create.body()).isEqualTo(409);
        assertThat(problemCode(create)).isEqualTo("plan_terminating");

        HttpResponse<String> subPlan = send("POST", "/api/v1/plans", JSON_TYPE, null, "{\"id\":\"pc.c.e\"}");
        assertThat(subPlan.statusCode()).as(subPlan.body()).isEqualTo(409);
        assertThat(problemCode(subPlan)).isEqualTo("plan_terminating");

        // Releasing the finalizer lets the collector remove the held task, then the plans.
        String taskId = JSON.readTree(held.body()).get("items").get(0).get("id").stringValue();
        String taskPath = "/api/v1/plans/pc.c.d/task/" + taskId;
        HttpResponse<String> task = send("GET", taskPath, null, null, null);
        String etag = task.headers().firstValue("ETag").orElseThrow();
        HttpResponse<String> cleared = send("PATCH", taskPath, PATCH_TYPE, etag, "{\"finalizers\":[]}");
        assertThat(cleared.statusCode()).as(cleared.body()).isEqualTo(200);

        awaitStatus("/api/v1/plans/pc.c.d", status -> status == 404);
        awaitStatus("/api/v1/plans/pc.c", status -> status == 404);
    }
}
