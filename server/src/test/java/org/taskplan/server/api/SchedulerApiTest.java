package org.taskplan.server.api;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import tools.jackson.databind.JsonNode;

/**
 * The scheduler on a running server, under its own system principal: it takes the leader lease and binds a task of a
 * top-level plan other than {@code root}. The extra property gives the test a context of its own: other API tests delete
 * role bindings in the shared one, which stops the operators there.
 */
@SpringBootTest(webEnvironment = WebEnvironment.RANDOM_PORT, properties = "taskplan.test.context=scheduler")
class SchedulerApiTest extends HttpApiTest {

    private static final String PLAN = "scheduled";
    private static final String BASE = "/api/v1/plans/" + PLAN;

    @Test
    void aReadyTaskOfATopLevelPlanIsBoundToAnIdleWorkspace() throws Exception {
        ensurePlan(PLAN);
        post(
                "workspace",
                "{\"id\":\"ws-1\",\"host\":\"h\",\"path\":\"/p\",\"repository\":\"r\",\"baseRef\":\"main\","
                        + "\"executors\":[\"shell\"],\"phase\":\"idle\","
                        + "\"lastHeartbeatTime\":\"2026-12-22T10:00:00Z\",\"labels\":{\"pool\":\"web\"}}");
        // keeps the workspace health operator from marking the workspace broken
        post("lease", "{\"id\":\"ws-1\",\"resourceType\":\"workspace\",\"ttl\":\"PT10M\"}");
        String task = createDay(
                PLAN,
                "task",
                "{\"title\":\"t\",\"spec\":\"s\",\"shellCommand\":\"true\",\"workspaceSelector\":{\"pool\":\"web\"}}");

        // ready label + one scheduling period, with margin
        Instant deadline = Instant.now().plus(Duration.ofSeconds(30));
        while (!get("task/" + task).has("workspace") && Instant.now().isBefore(deadline)) {
            Thread.sleep(200);
        }

        assertThat(get("task/" + task).path("workspace").stringValue()).isEqualTo("ws-1");
    }

    private void post(String type, String json) throws IOException, InterruptedException {
        HttpResponse<String> response = send("POST", BASE + "/" + type, JSON_TYPE, null, json);
        assertThat(response.statusCode()).as(response.body()).isEqualTo(201);
    }

    private JsonNode get(String path) throws IOException, InterruptedException {
        return JSON.readTree(send("GET", BASE + "/" + path, null, null, null).body());
    }
}
