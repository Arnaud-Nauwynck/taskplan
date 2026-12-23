package org.taskplan.server.api;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import org.springframework.test.annotation.DirtiesContext;
import org.taskplan.server.operators.ready.DagIndex;

/**
 * The built-in {@code dag-cycle-check} hook on the HTTP write path (decision taskplan-hde.6): a blockedBy or parent that would
 * close a cycle is refused with 422 {@code cycle} and the path.
 *
 * <p>The hook reads the ready operator's {@link DagIndex}, which the operator's informers feed from every plan. Each test waits
 * for the index to show the previous write before the next one, since the informer lags the write.
 */
@SpringBootTest(webEnvironment = WebEnvironment.RANDOM_PORT)
// The ready operator's informers need its role binding intact; other classes in the shared context revoke it, so this
// class
// starts from a fresh context.
@DirtiesContext(classMode = DirtiesContext.ClassMode.BEFORE_CLASS)
class TaskDagCycleTest extends HttpApiTest {

    private static final String PLAN = "root";

    @Autowired
    private DagIndex index;

    private static String tasks(String plan) {
        return "/api/v1/plans/" + plan + "/task";
    }

    private HttpResponse<String> create(String fields) throws IOException, InterruptedException {
        return send(
                "POST",
                tasks(PLAN),
                JSON_TYPE,
                null,
                "{\"title\":\"t\",\"spec\":\"s\",\"status\":\"unstarted\"," + fields + "}");
    }

    private HttpResponse<String> patch(String id, String fields) throws IOException, InterruptedException {
        return send("PATCH", tasks(PLAN) + "/" + id, PATCH_TYPE, null, fields);
    }

    private static String idOf(HttpResponse<String> response) {
        return JSON.readTree(response.body()).get("id").stringValue();
    }

    /** Waits until the index shows the task with this blockedBy list, as the informer feeds it after a write. */
    private void awaitBlockedBy(String id, String... blockers) throws InterruptedException {
        List<String> expected = List.of(blockers);
        long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        while (System.nanoTime() < deadline) {
            if (index.task(id).map(node -> node.blockedBy().equals(expected)).orElse(false)) {
                return;
            }
            Thread.sleep(10);
        }
        throw new AssertionError("the index never showed task " + id + " blocked by " + expected);
    }

    @Test
    void directCycleIsRefusedWith422AndItsPath() throws IOException, InterruptedException {
        String a = idOf(create("\"blockedBy\":[]"));
        String b = idOf(create("\"blockedBy\":[\"" + a + "\"]"));
        awaitBlockedBy(b, a);

        HttpResponse<String> response = patch(a, "{\"blockedBy\":[\"" + b + "\"]}");

        assertThat(response.statusCode()).isEqualTo(422);
        assertThat(response.body()).contains("cycle").contains(a + " -> " + b + " -> " + a);
    }

    @Test
    void transitiveCycleIsRefusedWith422AndItsPath() throws IOException, InterruptedException {
        String first = idOf(create("\"blockedBy\":[]"));
        String second = idOf(create("\"blockedBy\":[\"" + first + "\"]"));
        awaitBlockedBy(second, first);
        String third = idOf(create("\"blockedBy\":[\"" + second + "\"]"));
        awaitBlockedBy(third, second);

        HttpResponse<String> response = patch(first, "{\"blockedBy\":[\"" + third + "\"]}");

        assertThat(response.statusCode()).isEqualTo(422);
        assertThat(response.body())
                .contains("cycle")
                .contains(first + " -> " + third + " -> " + second + " -> " + first);
    }

    @Test
    void acyclicDependencyIsAccepted() throws IOException, InterruptedException {
        String a = idOf(create("\"blockedBy\":[]"));
        String b = idOf(create("\"blockedBy\":[]"));

        assertThat(patch(a, "{\"blockedBy\":[\"" + b + "\"]}").statusCode()).isEqualTo(200);
    }
}
