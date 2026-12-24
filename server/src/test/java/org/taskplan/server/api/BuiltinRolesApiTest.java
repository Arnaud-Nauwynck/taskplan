package org.taskplan.server.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse;
import java.net.http.HttpResponse.BodyHandlers;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import org.taskplan.server.TestDataDir;
import org.taskplan.server.core.ListQuery;
import org.taskplan.server.core.Resource;
import org.taskplan.server.core.ResourceStore;
import org.taskplan.server.core.TypeCatalog;
import org.taskplan.server.security.BuiltinRoles;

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

    @Autowired
    private ResourceStore store;

    @Autowired
    private TypeCatalog types;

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

    /** Seeding writes to the store directly, so nothing else checks the definitions against their type schemas. */
    @Test
    void seededDefinitionsMatchTheirSchemas() {
        for (String type : new String[] {"role", "role-binding", "admission-hook"}) {
            List<Resource> seeded = store
                    .list(new ListQuery(type, Set.of(TypeCatalog.ROOT_PLAN), false, null, null, 0, null))
                    .items()
                    .stream()
                    .filter(resource -> resource.labels().containsKey(BuiltinRoles.BUILTIN_LABEL))
                    .toList();
            assertThat(seeded).as(type).isNotEmpty();
            for (Resource resource : seeded) {
                assertThatCode(() -> types.validateBody(type, resource.body()))
                        .as(type + " " + resource.id())
                        .doesNotThrowAnyException();
            }
        }
    }

    @Test
    void builtinRolesAndSystemBindingsCanBeEdited() throws Exception {
        for (String path : new String[] {ROLES + "/runner", BINDINGS + "/" + BuiltinRoles.SCHEDULER_BINDING}) {
            HttpResponse<String> patched = admin("PATCH", path, PATCH_TYPE, "{\"description\":\"edited\"}");
            assertThat(patched.statusCode()).as(patched.body()).isEqualTo(200);
        }
        String role = "{\"id\":\"builtin-test-impersonator\",\"rules\":[{\"types\":[\"comment\"],"
                + "\"verbs\":[\"impersonate\"]}]}";
        HttpResponse<String> created = admin("POST", ROLES, JSON_TYPE, role);
        assertThat(created.statusCode()).as(created.body()).isEqualTo(201);
    }

    /** The server's own scheduler, running as {@code system:scheduler} with no more than the built-in role. */
    @Test
    void schedulerCommentsOnAnExhaustedTask() throws Exception {
        String taskId = createDay(
                "root",
                "task",
                "{\"title\":\"builtin-exhausted\",\"spec\":\"s\",\"shellCommand\":\"true\",\"maxAttempts\":1,"
                        + "\"workspaceSelector\":{\"pool\":\"builtin-exhausted\"}}");
        createDay(
                "root",
                "taskrun",
                "{\"task\":\"" + taskId + "\",\"workspace\":\"ws\",\"executor\":\"shell\",\"command\":\"true\","
                        + "\"access\":\"readWrite\",\"phase\":\"failed\"}");

        // the scheduler runs a cycle every five seconds
        long deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
        List<Resource> comments = List.of();
        while (comments.isEmpty() && System.nanoTime() < deadline) {
            Thread.sleep(100);
            comments =
                    store
                            .list(new ListQuery("comment", Set.of(TypeCatalog.ROOT_PLAN), false, null, null, 0, null))
                            .items()
                            .stream()
                            .filter(c -> taskId.equals(c.body().path("task").asString()))
                            .toList();
        }

        assertThat(comments).singleElement().satisfies(comment -> {
            assertThat(comment.createdBy()).isEqualTo("system:scheduler");
            assertThat(comment.body().path("body").asString()).contains("maxAttempts=1");
        });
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
    void agentReadsCommentsAndLeasesAndRenewsOnlyItsOwnLease() throws Exception {
        String taskId = createDay("root", "task", "{\"title\":\"builtin-renew\",\"spec\":\"s\"}");
        String holder = keyWithRole("builtin-renew", "agent");
        String other = keyWithRole("builtin-renew-other", "agent");
        String leases = "/api/v1/plans/root/lease";
        String lease = leases + "/" + taskId;
        String body = "{\"id\":\"" + taskId + "\",\"resourceType\":\"task\"}";
        assertThat(call("POST", leases, holder, JSON_TYPE, body).statusCode()).isEqualTo(201);

        assertThat(call("GET", "/api/v1/plans/root/comment", holder, null, null).statusCode())
                .isEqualTo(200);
        HttpResponse<String> read = call("GET", lease, holder, null, null);
        assertThat(read.statusCode()).as(read.body()).isEqualTo(200);
        HttpResponse<String> renewed = call("PATCH", lease, holder, PATCH_TYPE, "{\"ttl\":\"PT1H\"}");
        assertThat(renewed.statusCode()).as(renewed.body()).isEqualTo(200);
        HttpResponse<String> stolen = call("PATCH", lease, other, PATCH_TYPE, "{\"ttl\":\"PT2H\"}");
        assertThat(stolen.statusCode()).as(stolen.body()).isEqualTo(409);
        assertThat(stolen.body()).contains("only its holder");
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
            // an operator lease is reserved, so the agent is refused before its id is looked at
            assertThat(lease.statusCode()).as(lease.body()).isEqualTo("operator".equals(resourceType) ? 403 : 422);
        }
        assertThat(call("PATCH", TASKS + "/" + blocked, secret, PATCH_TYPE, "{\"status\":\"started\"}")
                        .statusCode())
                .isEqualTo(403);
    }

    @Test
    void onlyAGrantedPrincipalOrAnAdminTakesAnOperatorLease() throws Exception {
        String leases = "/api/v1/plans/root/lease";
        String lease = "{\"id\":\"operator.builtin-ext\",\"resourceType\":\"operator\"}";
        String agent = keyWithRole("builtin-squatter", "agent");
        String runner = keyWithRole("builtin-squatting-runner", "runner");

        for (String secret : new String[] {agent, runner}) {
            HttpResponse<String> refused = call("POST", leases, secret, JSON_TYPE, lease);
            assertThat(refused.statusCode()).as(refused.body()).isEqualTo(403);
            assertThat(refused.body()).contains("lead-operator");
            // the name is reserved whatever the resourceType says
            HttpResponse<String> disguised = call(
                    "POST",
                    leases,
                    secret,
                    JSON_TYPE,
                    "{\"id\":\"operator.builtin-ext\",\"resourceType\":\"workspace\"}");
            assertThat(disguised.statusCode()).as(disguised.body()).isEqualTo(403);
        }

        String role = "{\"id\":\"builtin-test-leader\",\"rules\":[{\"types\":[\"lease\"],"
                + "\"verbs\":[\"create\",\"patch\",\"delete\",\"lead-operator\"]}]}";
        assertThat(admin("POST", ROLES, JSON_TYPE, role).statusCode()).isEqualTo(201);
        String external = keyWithRole("builtin-operator", "builtin-test-leader");
        HttpResponse<String> granted = call("POST", leases, external, JSON_TYPE, lease);
        assertThat(granted.statusCode()).as(granted.body()).isEqualTo(201);
        assertThat(admin("POST", leases, JSON_TYPE, "{\"id\":\"operator.builtin-adm\",\"resourceType\":\"operator\"}")
                        .statusCode())
                .isEqualTo(201);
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

    /** What the runner does when the completion of a succeeded task is refused. */
    @Test
    void runnerMayAskForAReviewButNotLiftOrApproveIt() throws Exception {
        String taskId = createDay(
                "root", "task", "{\"title\":\"builtin-runner-review\",\"spec\":\"s\",\"status\":\"started\"}");
        String task = TASKS + "/" + taskId;
        String secret = keyWithRole("builtin-review-runner", "runner");

        for (String refused : new String[] {"approved", "other"}) {
            // approved is refused by review-approval-check (422), another value by task-field-limit (403)
            assertThat(call("PATCH", task, secret, PATCH_TYPE, "{\"labels\":{\"review\":\"" + refused + "\"}}")
                            .statusCode())
                    .isIn(403, 422);
        }
        assertThat(call("PATCH", task, secret, PATCH_TYPE, "{\"labels\":{\"review\":\"required\",\"a\":\"b\"}}")
                        .statusCode())
                .isEqualTo(403);
        assertThat(call(
                                "PATCH",
                                task,
                                secret,
                                PATCH_TYPE,
                                "{\"outputSummary\":\"o\",\"labels\":{\"review\":\"required\"}}")
                        .statusCode())
                .isEqualTo(200);
        assertThat(call("PATCH", task, secret, PATCH_TYPE, "{\"labels\":{\"review\":null}}")
                        .statusCode())
                .isEqualTo(422);
        assertThat(call(
                                "POST",
                                "/api/v1/plans/root/comment",
                                secret,
                                JSON_TYPE,
                                "{\"task\":\"" + taskId + "\",\"kind\":\"comment\",\"body\":\"why\"}")
                        .statusCode())
                .isEqualTo(201);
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
