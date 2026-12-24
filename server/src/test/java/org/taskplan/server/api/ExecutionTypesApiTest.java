package org.taskplan.server.api;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.net.http.HttpResponse;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;

/**
 * Built-in types of the execution model (PRD.md, Built-in types: workspace, workspace-pool, taskrun): they are
 * registered as built-in, their schemas accept the PRD examples and refuse invalid phases and executors.
 */
@SpringBootTest(webEnvironment = WebEnvironment.RANDOM_PORT)
class ExecutionTypesApiTest extends HttpApiTest {

    private static final String PLAN = "exec-types";
    private static final String WORKSPACE_ID = "exec/host-a/repo/slot-1";
    private static final String RUN_WORKSPACE_ID = "exec/host-a/repo/slot-run";
    private static final String WORKSPACES = "/api/v1/plans/" + PLAN + "/workspace";
    private static final String POOLS = "/api/v1/plans/" + PLAN + "/workspace-pool";
    private static final String TASKRUNS = "/api/v1/plans/" + PLAN + "/taskrun";

    @BeforeEach
    void setUp() throws IOException, InterruptedException {
        ensurePlan(PLAN);
    }

    private static String workspaceBody(String id, String phase) {
        return "{\"id\":\"" + id + "\",\"host\":\"host-a\",\"path\":\"/var/taskplan/ws/slot-1\","
                + "\"repository\":\"https://example.org/acme/monorepo.git\",\"baseRef\":\"main\","
                + "\"sparsePaths\":[\"services/api\"],\"submodules\":\"all\","
                + "\"labels\":{\"os\":\"linux\",\"arch\":\"amd64\",\"gpu\":\"false\"},"
                + "\"executors\":[\"shell\",\"prompt\"],\"phase\":\"" + phase + "\","
                + "\"usage\":{\"readWrite\":null,\"readOnly\":[]},"
                + "\"lastHeartbeatTime\":\"2026-12-22T03:00:00Z\",\"reuseCount\":0}";
    }

    private static String poolBody(String mode) {
        return "{\"id\":\"monorepo-pool\",\"template\":{\"repository\":\"https://example.org/acme/monorepo.git\","
                + "\"baseRef\":\"main\",\"cachePaths\":[\".m2\",\"node_modules\"],"
                + "\"executors\":[\"prompt\"]},"
                + "\"hostSelector\":{\"os\":\"linux\"},\"mode\":\"" + mode + "\","
                + "\"min\":0,\"max\":4,\"minIdle\":1,\"idleTimeout\":\"PT30M\",\"maxReuses\":20,"
                + "\"runTimeout\":\"PT1H\"}";
    }

    private static String taskrunBody(String workspace, String executor, String phase) {
        return "{\"workspace\":\"" + workspace + "\",\"executor\":\"" + executor + "\","
                + "\"command\":\"Fix the failing test\",\"access\":\"readWrite\",\"phase\":\"" + phase + "\","
                + "\"agent\":\"runner-a\",\"model\":\"claude-opus-5-6\",\"inputTokens\":1200,"
                + "\"outputTokens\":300,\"costUsd\":0.42,\"durationMs\":65000}";
    }

    @Test
    void executionTypesAreRegisteredAsBuiltin() throws IOException, InterruptedException {
        for (String type : new String[] {"workspace", "workspace-pool", "taskrun"}) {
            HttpResponse<String> response = send("GET", "/api/v1/plans/root/type/" + type, null, null, null);
            assertThat(response.statusCode()).as(type).isEqualTo(200);
            assertThat(JSON.readTree(response.body()).get("builtin").booleanValue())
                    .as(type)
                    .isTrue();
        }
    }

    @Test
    void workspaceWithPrdFieldsIsAccepted() throws IOException, InterruptedException {
        HttpResponse<String> created = send("POST", WORKSPACES, JSON_TYPE, null, workspaceBody(WORKSPACE_ID, "idle"));
        assertThat(created.statusCode()).isEqualTo(201);
        assertThat(JSON.readTree(created.body()).get("id").stringValue()).isEqualTo(WORKSPACE_ID);
    }

    @Test
    void workspaceWithUnknownPhaseIsRejected() throws IOException, InterruptedException {
        HttpResponse<String> response =
                send("POST", WORKSPACES, JSON_TYPE, null, workspaceBody("exec/host-a/repo/slot-bad", "sleeping"));
        assertThat(response.statusCode()).isEqualTo(422);
        assertThat(problemCode(response)).isEqualTo("schema_violation");
    }

    @Test
    void workspaceWithWorkflowExecutorIsRejected() throws IOException, InterruptedException {
        String body = workspaceBody("exec/host-a/repo/slot-wf", "idle").replace("\"shell\",\"prompt\"", "\"workflow\"");
        HttpResponse<String> response = send("POST", WORKSPACES, JSON_TYPE, null, body);
        assertThat(response.statusCode()).isEqualTo(422);
        assertThat(problemCode(response)).isEqualTo("schema_violation");
    }

    @Test
    void workspacePoolWithPushOrPullModeIsAccepted() throws IOException, InterruptedException {
        assertThat(send("POST", POOLS, JSON_TYPE, null, poolBody("pull")).statusCode())
                .isEqualTo(201);
        HttpResponse<String> unknownMode =
                send("POST", POOLS, JSON_TYPE, null, poolBody("hybrid").replace("monorepo-pool", "monorepo-pool-2"));
        assertThat(unknownMode.statusCode()).isEqualTo(422);
        assertThat(problemCode(unknownMode)).isEqualTo("schema_violation");
    }

    @Test
    void workspacePoolDurationsTheServerCannotReadAreRejected() throws IOException, InterruptedException {
        String pool = poolBody("pull").replace("monorepo-pool", "duration-pool");
        for (String bad : new String[] {"P1Y", "P1M", "P1W"}) {
            for (String body : new String[] {
                pool.replace("\"PT30M\"", "\"" + bad + "\""),
                pool.replace("\"maxReuses\"", "\"shutdownGracePeriod\":\"" + bad + "\",\"maxReuses\"")
            }) {
                HttpResponse<String> response = send("POST", POOLS, JSON_TYPE, null, body);
                assertThat(response.statusCode()).as(body).isEqualTo(422);
                assertThat(problemCode(response)).isEqualTo("schema_violation");
            }
        }
        // runTimeout is read by the runner, which counts calendar units
        assertThat(send("POST", POOLS, JSON_TYPE, null, pool.replace("\"PT1H\"", "\"P1W\""))
                        .statusCode())
                .isEqualTo(201);
    }

    @Test
    void taskrunWithPrdFieldsIsAcceptedAndInvalidPhaseOrExecutorIsRejected() throws IOException, InterruptedException {
        assertThat(send("POST", WORKSPACES, JSON_TYPE, null, workspaceBody(RUN_WORKSPACE_ID, "busy"))
                        .statusCode())
                .isEqualTo(201);

        HttpResponse<String> accepted =
                send("POST", TASKRUNS, JSON_TYPE, null, taskrunBody(RUN_WORKSPACE_ID, "prompt", "pending"));
        assertThat(accepted.statusCode()).isEqualTo(201);
        assertThat(JSON.readTree(accepted.body()).get("id").stringValue()).matches("\\d{4}-\\d{2}-\\d{2}:\\d+");

        HttpResponse<String> badPhase =
                send("POST", TASKRUNS, JSON_TYPE, null, taskrunBody(RUN_WORKSPACE_ID, "prompt", "done"));
        assertThat(badPhase.statusCode()).isEqualTo(422);
        assertThat(problemCode(badPhase)).isEqualTo("schema_violation");

        HttpResponse<String> workflow =
                send("POST", TASKRUNS, JSON_TYPE, null, taskrunBody(RUN_WORKSPACE_ID, "workflow", "pending"));
        assertThat(workflow.statusCode()).isEqualTo(422);
        assertThat(problemCode(workflow)).isEqualTo("schema_violation");
    }
}
