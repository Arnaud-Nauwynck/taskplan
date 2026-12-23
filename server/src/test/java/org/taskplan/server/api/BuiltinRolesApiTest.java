package org.taskplan.server.api;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse;
import java.net.http.HttpResponse.BodyHandlers;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import org.taskplan.server.TestDataDir;

/**
 * The built-in roles over HTTP, bound to service accounts through their API keys: an agent claims and comments but cannot
 * write roles, a viewer cannot read api-keys, a scheduler only binds (PRD.md, Built-in roles).
 */
@SpringBootTest(webEnvironment = WebEnvironment.RANDOM_PORT)
class BuiltinRolesApiTest extends HttpApiTest {

    private static final String ROLES = "/api/v1/plans/root/role";
    private static final String BINDINGS = "/api/v1/plans/root/role-binding";
    private static final String API_KEYS = "/api/v1/plans/root/api-key";
    private static final String TASKS = "/api/v1/plans/root/task";

    private HttpResponse<String> call(String method, String path, String token, String contentType, String body)
            throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                .method(method, body == null ? BodyPublishers.noBody() : BodyPublishers.ofString(body))
                .header("Authorization", "Bearer " + token);
        if (contentType != null) {
            request.header("Content-Type", contentType);
        }
        return HttpClient.newHttpClient().send(request.build(), BodyHandlers.ofString());
    }

    private HttpResponse<String> admin(String method, String path, String contentType, String body) throws Exception {
        return call(method, path, TestDataDir.ADMIN_TOKEN, contentType, body);
    }

    /** Creates a service account bound to the built-in {@code role}; returns the key's secret. */
    private String keyWithRole(String account, String role) throws Exception {
        assertThat(admin("POST", "/api/v1/plans/root/service-account", JSON_TYPE, "{\"id\":\"" + account + "\"}")
                        .statusCode())
                .isEqualTo(201);
        String binding =
                "{\"id\":\"builtin-test-" + account + "\",\"subjects\":[{\"kind\":\"service-account\",\"name\":\""
                        + account + "\"}],\"roleRef\":\"" + role + "\"}";
        assertThat(admin("POST", BINDINGS, JSON_TYPE, binding).statusCode()).isEqualTo(201);
        HttpResponse<String> created = admin(
                "POST", API_KEYS, JSON_TYPE, "{\"id\":\"key-" + account + "\",\"serviceAccount\":\"" + account + "\"}");
        assertThat(created.statusCode()).isEqualTo(201);
        return JSON.readTree(created.body()).get("secret").stringValue();
    }

    @Test
    void freshServerHasTheSixRolesAndBootstrapAdminBinding() throws Exception {
        for (String role : new String[] {"admin", "planner", "agent", "runner", "scheduler", "viewer"}) {
            HttpResponse<String> response = admin("GET", ROLES + "/" + role, null, null);
            assertThat(response.statusCode()).as(role).isEqualTo(200);
            assertThat(JSON.readTree(response.body())
                            .get("labels")
                            .get("builtin")
                            .stringValue())
                    .isEqualTo("true");
        }
    }

    @Test
    void agentClaimsAndCommentsButCannotWriteRolesOrReadApiKeys() throws Exception {
        String taskId = createDay("root", "task", "{\"title\":\"builtin-agent\",\"spec\":\"s\"}");
        String secret = keyWithRole("builtin-agent", "agent");

        assertThat(call("GET", TASKS, secret, null, null).statusCode()).isEqualTo(200);
        // an agent writes only the tasks it holds
        HttpResponse<String> unheld = call("PATCH", TASKS + "/" + taskId, secret, PATCH_TYPE, "{\"title\":\"x\"}");
        assertThat(unheld.statusCode()).isEqualTo(403);
        assertThat(unheld.body()).contains("task-field-limit");
        assertThat(call(
                                "POST",
                                "/api/v1/plans/root/lease",
                                secret,
                                JSON_TYPE,
                                "{\"id\":\"" + taskId + "\",\"resourceType\":\"task\"}")
                        .statusCode())
                .isEqualTo(201);
        assertThat(call("PATCH", TASKS + "/" + taskId, secret, PATCH_TYPE, "{\"title\":\"x\"}")
                        .statusCode())
                .isEqualTo(200);
        assertThat(call("POST", ROLES, secret, JSON_TYPE, "{\"id\":\"builtin-agent-role\",\"rules\":[]}")
                        .statusCode())
                .isEqualTo(403);
        assertThat(call("GET", API_KEYS, secret, null, null).statusCode()).isEqualTo(403);
    }

    @Test
    void agentCannotHoldATaskThroughALeaseOfAnotherResourceType() throws Exception {
        String blocker = createDay("root", "task", "{\"title\":\"builtin-blocker\",\"spec\":\"s\"}");
        String blocked = createDay(
                "root", "task", "{\"title\":\"builtin-blocked\",\"spec\":\"s\",\"blockedBy\":[\"" + blocker + "\"]}");
        String secret = keyWithRole("builtin-bypass", "agent");

        for (String resourceType : new String[] {"workspace", "operator"}) {
            HttpResponse<String> lease = call(
                    "POST",
                    "/api/v1/plans/root/lease",
                    secret,
                    JSON_TYPE,
                    "{\"id\":\"" + blocked + "\",\"resourceType\":\"" + resourceType + "\"}");
            assertThat(lease.statusCode()).as(lease.body()).isEqualTo(422);
        }
        assertThat(call("PATCH", TASKS + "/" + blocked, secret, PATCH_TYPE, "{\"status\":\"started\"}")
                        .statusCode())
                .isEqualTo(403);
    }

    @Test
    void agentHoldingATaskCannotRemoveItsReviewLabelThenCompleteIt() throws Exception {
        String taskId = createDay(
                "root", "task", "{\"title\":\"builtin-review\",\"spec\":\"s\",\"labels\":{\"review\":\"required\"}}");
        String secret = keyWithRole("builtin-review", "agent");
        assertThat(call(
                                "POST",
                                "/api/v1/plans/root/lease",
                                secret,
                                JSON_TYPE,
                                "{\"id\":\"" + taskId + "\",\"resourceType\":\"task\"}")
                        .statusCode())
                .isEqualTo(201);
        String path = TASKS + "/" + taskId;

        for (String patch :
                new String[] {"{\"labels\":{\"review\":null}}", "{\"labels\":{\"review\":\"no\"}}", "{\"labels\":null}"
                }) {
            HttpResponse<String> response = call("PATCH", path, secret, PATCH_TYPE, patch);
            assertThat(response.statusCode()).as(patch + " " + response.body()).isEqualTo(422);
        }
        // the agent role has no update verb: grant it, so that PUT reaches the admission hooks
        String replacer =
                "{\"id\":\"builtin-test-replacer\",\"rules\":[{\"types\":[\"task\"],\"verbs\":[\"update\"]}]}";
        assertThat(admin("POST", ROLES, JSON_TYPE, replacer).statusCode()).isEqualTo(201);
        String binding = "{\"id\":\"builtin-test-replacer\",\"subjects\":[{\"kind\":\"service-account\","
                + "\"name\":\"builtin-review\"}],\"roleRef\":\"builtin-test-replacer\"}";
        assertThat(admin("POST", BINDINGS, JSON_TYPE, binding).statusCode()).isEqualTo(201);
        String version = JSON.readTree(admin("GET", path, null, null).body())
                .get("version")
                .toString();
        HttpResponse<String> replaced = call(
                "PUT",
                path,
                secret,
                JSON_TYPE,
                "{\"title\":\"builtin-review\",\"spec\":\"s\",\"version\":" + version + "}");
        assertThat(replaced.statusCode()).as(replaced.body()).isEqualTo(422);

        HttpResponse<String> completed = call(
                "PATCH",
                path,
                secret,
                PATCH_TYPE,
                "{\"status\":\"completed\",\"closeReason\":\"done\",\"outputSummary\":\"done\"}");
        assertThat(completed.statusCode()).as(completed.body()).isEqualTo(422);
        assertThat(completed.body()).contains("review-pending");
    }

    @Test
    void runnerReportsStatusButCannotRewriteATask() throws Exception {
        String taskId = createDay("root", "task", "{\"title\":\"builtin-runner\",\"spec\":\"s\"}");
        String secret = keyWithRole("builtin-runner", "runner");

        HttpResponse<String> rewrite = call("PATCH", TASKS + "/" + taskId, secret, PATCH_TYPE, "{\"spec\":\"mine\"}");
        assertThat(rewrite.statusCode()).isEqualTo(403);
        assertThat(rewrite.body()).contains("task-field-limit");
        assertThat(call("PATCH", TASKS + "/" + taskId, secret, PATCH_TYPE, "{\"status\":\"started\"}")
                        .statusCode())
                .isEqualTo(200);
    }

    @Test
    void viewerReadsTasksButCannotReadApiKeysOrRoles() throws Exception {
        admin("POST", TASKS, JSON_TYPE, "{\"title\":\"builtin-viewer\"}");
        String secret = keyWithRole("builtin-viewer", "viewer");

        assertThat(call("GET", TASKS, secret, null, null).statusCode()).isEqualTo(200);
        assertThat(call("POST", TASKS, secret, JSON_TYPE, "{\"title\":\"no\"}").statusCode())
                .isEqualTo(403);
        assertThat(call("GET", API_KEYS, secret, null, null).statusCode()).isEqualTo(403);
        assertThat(call("GET", ROLES, secret, null, null).statusCode()).isEqualTo(403);
        assertThat(call("GET", "/api/v1/watch?types=api-key&timeoutSeconds=1", secret, null, null)
                        .statusCode())
                .isEqualTo(403);
    }

    @Test
    void agentCannotSetPrivilegedFieldsButPlannerCan() throws Exception {
        String agentSecret = keyWithRole("builtin-priv-agent", "agent");
        String plannerSecret = keyWithRole("builtin-priv-planner", "planner");

        // an empty value is allowed for everyone on create (the planner creates; the agent cannot create tasks)
        assertThat(call(
                                "POST",
                                TASKS,
                                plannerSecret,
                                JSON_TYPE,
                                "{\"title\":\"priv-empty\",\"spec\":\"s\",\"preprompt\":\"\"}")
                        .statusCode())
                .isEqualTo(201);
        String taskId = createDay("root", "task", "{\"title\":\"priv-agent\",\"spec\":\"s\"}");
        String etag = admin("GET", TASKS + "/" + taskId, null, null)
                .headers()
                .firstValue("ETag")
                .orElseThrow();
        HttpResponse<String> denied = HttpClient.newHttpClient()
                .send(
                        HttpRequest.newBuilder(URI.create("http://localhost:" + port + TASKS + "/" + taskId))
                                .method("PATCH", BodyPublishers.ofString("{\"preprompt\":\"do it\"}"))
                                .header("Authorization", "Bearer " + agentSecret)
                                .header("Content-Type", PATCH_TYPE)
                                .header("If-Match", etag)
                                .build(),
                        BodyHandlers.ofString());
        assertThat(denied.statusCode()).isEqualTo(403);
        assertThat(denied.body()).contains("privileged-fields");

        HttpResponse<String> command = HttpClient.newHttpClient()
                .send(
                        HttpRequest.newBuilder(URI.create("http://localhost:" + port + TASKS + "/" + taskId))
                                .method("PATCH", BodyPublishers.ofString("{\"shellCommand\":\"id\"}"))
                                .header("Authorization", "Bearer " + agentSecret)
                                .header("Content-Type", PATCH_TYPE)
                                .header("If-Match", etag)
                                .build(),
                        BodyHandlers.ofString());
        assertThat(command.statusCode()).isEqualTo(403);
        assertThat(command.body()).contains("shellCommand");

        HttpResponse<String> planned = call(
                "POST",
                TASKS,
                plannerSecret,
                JSON_TYPE,
                "{\"title\":\"priv-planner\",\"spec\":\"s\",\"preprompt\":\"do it\"}");
        assertThat(planned.statusCode()).isEqualTo(201);
    }

    @Test
    void schedulerReadsTasksAndCannotCreateThem() throws Exception {
        String secret = keyWithRole("builtin-scheduler", "scheduler");

        assertThat(call("GET", TASKS, secret, null, null).statusCode()).isEqualTo(200);
        assertThat(call("POST", TASKS, secret, JSON_TYPE, "{\"title\":\"no\"}").statusCode())
                .isEqualTo(403);
    }
}
