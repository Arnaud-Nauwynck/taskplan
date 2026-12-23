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
 * The workspace health operator on a running server, under its own system principal. The extra property gives the test a
 * context of its own: other API tests delete role bindings in the shared one, which stops the operators there.
 */
@SpringBootTest(webEnvironment = WebEnvironment.RANDOM_PORT, properties = "taskplan.test.context=workspace-health")
class WorkspaceHealthApiTest extends HttpApiTest {

    private static final String PLAN = "ws-health";
    private static final String BASE = "/api/v1/plans/" + PLAN;

    @Test
    void aRunnerThatStopsItsHeartbeatLosesItsWorkspaceAndItsTaskIsRequeued() throws Exception {
        ensurePlan(PLAN);
        post(
                "workspace",
                "{\"id\":\"ws-1\",\"host\":\"h\",\"path\":\"/p\",\"repository\":\"r\",\"baseRef\":\"main\","
                        + "\"executors\":[\"shell\"],\"phase\":\"idle\",\"lastHeartbeatTime\":\"2026-12-22T10:00:00Z\"}");
        // the runner's lease, never renewed; longer than the operator period, so the operator sees it alive
        post("lease", "{\"id\":\"ws-1\",\"resourceType\":\"workspace\",\"ttl\":\"PT8S\"}");
        String task = createDay(PLAN, "task", "{\"title\":\"t\",\"spec\":\"s\"}");
        post("lease", "{\"id\":\"" + task + "\",\"resourceType\":\"task\",\"ttl\":\"PT10M\"}");
        patch("task/" + task, "{\"workspace\":\"ws-1\",\"status\":\"started\"}");
        String run = createDay(
                PLAN,
                "taskrun",
                "{\"task\":\"" + task + "\",\"workspace\":\"ws-1\",\"executor\":\"shell\",\"command\":\"true\","
                        + "\"access\":\"readWrite\",\"phase\":\"running\"}");
        patch("workspace/ws-1", "{\"phase\":\"busy\",\"usage\":{\"readWrite\":\"" + run + "\"}}");

        // lease TTL + reaper interval + one operator period, with margin
        Instant deadline = Instant.now().plus(Duration.ofSeconds(30));
        while (get("task/" + task).has("workspace") && Instant.now().isBefore(deadline)) {
            Thread.sleep(200);
        }

        JsonNode requeued = get("task/" + task);
        assertThat(requeued.has("workspace")).isFalse();
        assertThat(requeued.get("status").stringValue()).isEqualTo("unstarted");
        JsonNode failed = get("taskrun/" + run);
        assertThat(failed.get("phase").stringValue()).isEqualTo("failed");
        assertThat(failed.get("reason").stringValue()).isEqualTo("stuck");
        JsonNode workspace = get("workspace/ws-1");
        assertThat(workspace.get("phase").stringValue()).isEqualTo("broken");
        assertThat(workspace.path("usage").has("readWrite")).isFalse();
        assertThat(send("GET", BASE + "/lease/" + task, null, null, null).statusCode())
                .isEqualTo(404);
    }

    private void post(String type, String json) throws IOException, InterruptedException {
        HttpResponse<String> response = send("POST", BASE + "/" + type, JSON_TYPE, null, json);
        assertThat(response.statusCode()).as(response.body()).isEqualTo(201);
    }

    private void patch(String path, String json) throws IOException, InterruptedException {
        HttpResponse<String> response = send("PATCH", BASE + "/" + path, PATCH_TYPE, null, json);
        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
    }

    private JsonNode get(String path) throws IOException, InterruptedException {
        return JSON.readTree(send("GET", BASE + "/" + path, null, null, null).body());
    }
}
