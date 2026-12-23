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
import tools.jackson.databind.JsonNode;

/** {@code Taskplan-As} attributes a write to another actor for principals with the impersonate verb. */
@SpringBootTest(webEnvironment = WebEnvironment.RANDOM_PORT)
class ImpersonationApiTest extends HttpApiTest {

    private static final String TASKS = "/api/v1/plans/root/task";
    private static final String COMMENTS = "/api/v1/plans/root/comment";

    private HttpResponse<String> post(String path, String token, String as, String body) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                .method("POST", BodyPublishers.ofString(body))
                .header("Authorization", "Bearer " + token)
                .header("Content-Type", JSON_TYPE);
        if (as != null) {
            request.header("Taskplan-As", as);
        }
        return HttpClient.newHttpClient().send(request.build(), BodyHandlers.ofString());
    }

    private String keyWithRole(String account, String role) throws Exception {
        String admin = TestDataDir.ADMIN_TOKEN;
        post("/api/v1/plans/root/service-account", admin, null, "{\"id\":\"" + account + "\"}");
        post(
                "/api/v1/plans/root/role-binding",
                admin,
                null,
                "{\"id\":\"as-test-" + account + "\",\"subjects\":[{\"kind\":\"service-account\",\"name\":\"" + account
                        + "\"}],\"roleRef\":\"" + role + "\"}");
        HttpResponse<String> key = post(
                "/api/v1/plans/root/api-key",
                admin,
                null,
                "{\"id\":\"key-" + account + "\",\"serviceAccount\":\"" + account + "\"}");
        assertThat(key.statusCode()).isEqualTo(201);
        return JSON.readTree(key.body()).get("secret").stringValue();
    }

    private static String comment(String task) {
        return "{\"task\":\"" + task + "\",\"body\":\"done\"}";
    }

    @Test
    void adminWriteIsAttributedToTheNamedUserAndAuditedWithBoth() throws Exception {
        HttpResponse<String> created =
                post(TASKS, TestDataDir.ADMIN_TOKEN, "user:alice", "{\"title\":\"as-alice\",\"spec\":\"s\"}");

        assertThat(created.statusCode()).isEqualTo(201);
        JsonNode task = JSON.readTree(created.body());
        assertThat(task.get("createdBy").stringValue()).isEqualTo("user:alice");
        String path = "/api/v1/audit?type=task&id=" + task.get("id").stringValue();
        JsonNode audit = JSON.readTree(send("GET", path, null, null, null).body())
                .get("items")
                .get(0);
        assertThat(audit.get("actor").stringValue()).isEqualTo("user:alice");
        assertThat(audit.get("impersonatedBy").stringValue()).isEqualTo("user:admin");
    }

    @Test
    void theSystemPrincipalCannotBeImpersonated() throws Exception {
        HttpResponse<String> refused =
                post(TASKS, TestDataDir.ADMIN_TOKEN, "system:reaper", "{\"title\":\"as-system\"}");

        assertThat(refused.statusCode()).isEqualTo(400);
    }

    @Test
    void aRoleWithoutTheVerbIsRefused() throws Exception {
        String planner = keyWithRole("as-planner", "planner");

        HttpResponse<String> refused = post(TASKS, planner, "user:alice", "{\"title\":\"as-no\",\"spec\":\"s\"}");

        assertThat(refused.statusCode()).isEqualTo(403);
        assertThat(problemCode(refused)).isEqualTo("forbidden");
    }

    @Test
    void aRunnerCommentsOnlyAsTheAgentOfItsOwnTaskRun() throws Exception {
        String task = createDay("root", "task", "{\"title\":\"as-runner\",\"spec\":\"s\"}");
        String runner = keyWithRole("as-runner", "runner");
        assertThat(post(COMMENTS, runner, "claude-1", comment(task)).statusCode())
                .isEqualTo(403);
        HttpResponse<String> run = post(
                "/api/v1/plans/root/taskrun",
                runner,
                null,
                "{\"task\":\"" + task + "\",\"workspace\":\"as/ws\",\"executor\":\"prompt\",\"command\":\"c\","
                        + "\"access\":\"readWrite\",\"phase\":\"running\",\"agent\":\"claude-1\"}");
        assertThat(run.statusCode()).as(run.body()).isEqualTo(201);

        HttpResponse<String> posted = post(COMMENTS, runner, "claude-1", comment(task));

        assertThat(posted.statusCode()).as(posted.body()).isEqualTo(201);
        assertThat(JSON.readTree(posted.body()).get("createdBy").stringValue()).isEqualTo("agent:claude-1");
        assertThat(post(COMMENTS, runner, "claude-2", comment(task)).statusCode())
                .isEqualTo(403);
        // a user name is only ever read as an agent name, and no taskrun has it
        assertThat(post(COMMENTS, runner, "user:admin", comment(task)).statusCode())
                .isEqualTo(403);
        assertThat(post(TASKS, runner, "claude-1", "{\"title\":\"as-task\"}").statusCode())
                .isEqualTo(403);
    }
}
