package org.taskplan.server.api;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpResponse.BodyHandlers;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;

/**
 * Deleting a busy workspace (PRD.md, Garbage collection, Busy workspace): refused with 409 {@code busy} while a workspace
 * lease or an unfinished taskrun exists, unless an admin forces it.
 *
 * <p>The extra property gives the test a context of its own, so the operators' role bindings survive other tests' cleanup.
 */
@SpringBootTest(webEnvironment = WebEnvironment.RANDOM_PORT, properties = "taskplan.test.context=busy-workspace")
class BusyWorkspaceTest extends HttpApiTest {

    private static final String PLAN = "ws-busy";
    private static final String BASE = "/api/v1/plans/" + PLAN;

    @BeforeEach
    void setUp() throws IOException, InterruptedException {
        ensurePlan(PLAN);
    }

    @Test
    void aLeasedWorkspaceIsDeletedOnlyWithForce() throws IOException, InterruptedException {
        workspace(PLAN, "leased");
        lease("leased", "PT10M");

        assertBusy(send("DELETE", BASE + "/workspace/leased", null, null, null));
        assertBusy(send("DELETE", BASE + "/workspace/leased?dryRun=true", null, null, null));
        assertBusy(send("DELETE", BASE + "/workspace/leased?force=false", null, null, null));
        assertThat(status("workspace/leased")).isEqualTo(200);

        assertStatus(send("DELETE", BASE + "/workspace/leased?force=true", null, null, null), 200);
        assertThat(status("workspace/leased")).isEqualTo(404);
    }

    @Test
    void anExpiredOrReleasedLeaseDoesNotHoldTheWorkspace() throws Exception {
        workspace(PLAN, "expired");
        lease("expired", "PT1S");
        workspace(PLAN, "released");
        lease("released", "PT10M");
        assertStatus(send("DELETE", BASE + "/lease/released", null, null, null), 200);
        Thread.sleep(1500);

        assertStatus(send("DELETE", BASE + "/workspace/expired", null, null, null), 200);
        assertStatus(send("DELETE", BASE + "/workspace/released", null, null, null), 200);
    }

    @Test
    void anUnfinishedTaskrunHoldsTheWorkspaceUntilItEnds() throws IOException, InterruptedException {
        for (String phase : new String[] {"pending", "running"}) {
            String id = "run-" + phase;
            workspace(PLAN, id);
            String run = run(PLAN, id, phase);

            HttpResponse<String> refused = send("DELETE", BASE + "/workspace/" + id, null, null, null);
            assertBusy(refused);
            assertThat(refused.body()).contains(run);

            assertStatus(send("PATCH", BASE + "/taskrun/" + run, PATCH_TYPE, null, "{\"phase\":\"succeeded\"}"), 200);
            assertStatus(send("DELETE", BASE + "/workspace/" + id, null, null, null), 200);
        }
    }

    @Test
    void aTaskrunOfASubPlanHoldsTheWorkspace() throws IOException, InterruptedException {
        ensurePlan(PLAN + ".sub");
        workspace(PLAN, "shared");
        run(PLAN + ".sub", "shared", "running");

        assertBusy(send("DELETE", BASE + "/workspace/shared", null, null, null));
    }

    @Test
    void aForcedDeleteKeepsTheFinalizersAndMayBeRepeated() throws IOException, InterruptedException {
        workspace(PLAN, "held");
        String etag = send("GET", BASE + "/workspace/held", null, null, null)
                .headers()
                .firstValue("ETag")
                .orElseThrow();
        assertStatus(
                send(
                        "PATCH",
                        BASE + "/workspace/held",
                        PATCH_TYPE,
                        etag,
                        "{\"finalizers\":[\"runner.taskplan/cleanup\"]}"),
                200);
        lease("held", "PT10M");

        assertBusy(send("DELETE", BASE + "/workspace/held", null, null, null));
        assertStatus(send("DELETE", BASE + "/workspace/held?force=true", null, null, null), 202);
        // already being deleted: the runner still holds its lease, and a repeated delete is not refused
        assertStatus(send("DELETE", BASE + "/workspace/held", null, null, null), 202);
    }

    @Test
    void forceNeedsTheAdminRole() throws Exception {
        workspace(PLAN, "guarded");
        assertStatus(
                send("POST", "/api/v1/plans/root/service-account", JSON_TYPE, null, "{\"id\":\"busy-runner\"}"), 201);
        HttpResponse<String> key = send(
                "POST",
                "/api/v1/plans/root/api-key",
                JSON_TYPE,
                null,
                "{\"id\":\"busy-runner-key\",\"serviceAccount\":\"busy-runner\"}");
        assertStatus(key, 201);
        String token = JSON.readTree(key.body()).get("secret").stringValue();
        assertStatus(
                send(
                        "POST",
                        "/api/v1/plans/root/role-binding",
                        JSON_TYPE,
                        null,
                        "{\"id\":\"busy-runner\",\"subjects\":[{\"kind\":\"service-account\","
                                + "\"name\":\"busy-runner\"}],\"roleRef\":\"runner\"}"),
                201);

        assertStatus(deleteAs(token, BASE + "/workspace/guarded?force=true"), 403);
        assertThat(status("workspace/guarded")).isEqualTo(200);
        assertStatus(deleteAs(token, BASE + "/workspace/guarded"), 200);
    }

    @Test
    void aPlanCascadeRemovesABusyWorkspace() throws Exception {
        String plan = PLAN + ".doomed";
        ensurePlan(plan);
        workspace(plan, "doomed-ws");
        assertStatus(
                send(
                        "POST",
                        "/api/v1/plans/" + plan + "/lease",
                        JSON_TYPE,
                        null,
                        "{\"id\":\"doomed-ws\",\"resourceType\":\"workspace\",\"ttl\":\"PT10M\"}"),
                201);

        assertStatus(send("DELETE", "/api/v1/plans/" + plan + "?cascade=true", null, null, null), 202);

        for (int i = 0; i < 100; i++) {
            if (send("GET", "/api/v1/plans/" + plan, null, null, null).statusCode() == 404) {
                return;
            }
            Thread.sleep(100);
        }
        throw new AssertionError("the plan was not removed");
    }

    private HttpResponse<String> deleteAs(String token, String path) throws IOException, InterruptedException {
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                .DELETE()
                .header("Authorization", "Bearer " + token)
                .build();
        return HttpClient.newHttpClient().send(request, BodyHandlers.ofString());
    }

    private void workspace(String plan, String id) throws IOException, InterruptedException {
        assertStatus(
                send(
                        "POST",
                        "/api/v1/plans/" + plan + "/workspace",
                        JSON_TYPE,
                        null,
                        "{\"id\":\"" + id + "\",\"host\":\"h\",\"path\":\"/p\",\"repository\":\"r\","
                                + "\"baseRef\":\"main\",\"executors\":[\"shell\"],\"phase\":\"idle\","
                                + "\"lastHeartbeatTime\":\"2026-12-22T10:00:00Z\"}"),
                201);
    }

    private void lease(String id, String ttl) throws IOException, InterruptedException {
        assertStatus(
                send(
                        "POST",
                        BASE + "/lease",
                        JSON_TYPE,
                        null,
                        "{\"id\":\"" + id + "\",\"resourceType\":\"workspace\",\"ttl\":\"" + ttl + "\"}"),
                201);
    }

    private String run(String plan, String workspace, String phase) throws IOException, InterruptedException {
        return createDay(
                plan,
                "taskrun",
                "{\"workspace\":\"" + workspace + "\",\"executor\":\"shell\",\"command\":\"true\","
                        + "\"access\":\"readWrite\",\"phase\":\"" + phase + "\"}");
    }

    private int status(String path) throws IOException, InterruptedException {
        return send("GET", BASE + "/" + path, null, null, null).statusCode();
    }

    private static void assertStatus(HttpResponse<String> response, int status) {
        assertThat(response.statusCode()).as(response.body()).isEqualTo(status);
    }

    private static void assertBusy(HttpResponse<String> response) {
        assertStatus(response, 409);
        assertThat(problemCode(response)).isEqualTo("busy");
    }
}
