package org.taskplan.server.api;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;

/** Checks that span several resources hold when the writes that could break them run at the same time. */
@SpringBootTest(webEnvironment = WebEnvironment.RANDOM_PORT)
class ConcurrentWriteApiTest extends HttpApiTest {

    private static final int ROUNDS = 25;
    private static final String PLAN = "concurrent";

    @Test
    void twoWritesCannotCloseADagCycleTogether() throws Exception {
        ensurePlan(PLAN);
        String tasks = "/api/v1/plans/" + PLAN + "/task";
        for (int round = 0; round < ROUNDS; round++) {
            String a = createDay(PLAN, "task", "{\"title\":\"a\",\"spec\":\"s\"}");
            String b = createDay(PLAN, "task", "{\"title\":\"b\",\"spec\":\"s\"}");

            List<Integer> statuses = inParallel(List.of(
                    () -> send("PATCH", tasks + "/" + a, PATCH_TYPE, null, "{\"blockedBy\":[\"" + b + "\"]}"),
                    () -> send("PATCH", tasks + "/" + b, PATCH_TYPE, null, "{\"blockedBy\":[\"" + a + "\"]}")));

            assertThat(statuses).containsExactlyInAnyOrder(200, 422);
        }
    }

    @Test
    void anIdIsCreatedOnceInAPlanTree() throws Exception {
        ensurePlan(PLAN);
        ensurePlan(PLAN + ".sub");
        for (int round = 0; round < ROUNDS; round++) {
            String body = "{\"id\":\"shared-" + round + "\",\"rules\":[]}";
            ensureType("{\"id\":\"marker\",\"idStrategy\":\"name\",\"scope\":\"plan\"}");

            List<Integer> statuses = inParallel(List.of(
                    () -> send("POST", "/api/v1/plans/" + PLAN + "/marker", JSON_TYPE, null, body),
                    () -> send("POST", "/api/v1/plans/" + PLAN + ".sub/marker", JSON_TYPE, null, body)));

            assertThat(statuses).containsExactlyInAnyOrder(201, 409);
        }
    }

    private static List<Integer> inParallel(List<Callable<HttpResponse<String>>> calls)
            throws InterruptedException, ExecutionException, IOException {
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Integer> statuses = new ArrayList<>();
            for (Future<HttpResponse<String>> response : executor.invokeAll(calls)) {
                statuses.add(response.get().statusCode());
            }
            return statuses;
        }
    }
}
