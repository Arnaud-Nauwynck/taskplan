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
import org.springframework.test.annotation.DirtiesContext;
import org.taskplan.server.TestDataDir;
import tools.jackson.databind.JsonNode;

/**
 * Roles, role bindings and the enforcement of the permission table over HTTP: default deny, grants by binding, the security
 * types, watch, whoami, audit and the break-glass admin.
 */
@SpringBootTest(webEnvironment = WebEnvironment.RANDOM_PORT)
class RbacApiTest extends HttpApiTest {

    private static final String ROLES = "/api/v1/plans/root/role";
    private static final String BINDINGS = "/api/v1/plans/root/role-binding";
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

    /** Creates a service account and an API key for it; returns the secret. Names are unique per test. */
    private String keyFor(String account) throws Exception {
        assertThat(admin("POST", "/api/v1/plans/root/service-account", JSON_TYPE, "{\"id\":\"" + account + "\"}")
                        .statusCode())
                .isEqualTo(201);
        HttpResponse<String> created = admin(
                "POST",
                "/api/v1/plans/root/api-key",
                JSON_TYPE,
                "{\"id\":\"key-" + account + "\",\"serviceAccount\":\"" + account + "\"}");
        assertThat(created.statusCode()).isEqualTo(201);
        return JSON.readTree(created.body()).get("secret").stringValue();
    }

    private void role(String id, String rules) throws Exception {
        assertThat(admin("POST", ROLES, JSON_TYPE, "{\"id\":\"" + id + "\",\"rules\":" + rules + "}")
                        .statusCode())
                .isEqualTo(201);
    }

    private void bind(String id, String account, String roleName) throws Exception {
        String body = "{\"id\":\"" + id + "\",\"subjects\":[{\"kind\":\"service-account\",\"name\":\"" + account
                + "\"}],\"roleRef\":\"" + roleName + "\"}";
        assertThat(admin("POST", BINDINGS, JSON_TYPE, body).statusCode()).isEqualTo(201);
    }

    @Test
    void defaultDenyForAPrincipalWithoutBindings() throws Exception {
        String secret = keyFor("rbac-nobody");

        assertThat(call("GET", TASKS, secret, null, null).statusCode()).isEqualTo(403);
        assertThat(call("GET", "/api/v1/plans/root", secret, null, null).statusCode())
                .isEqualTo(403);
        assertThat(call("POST", "/api/v1/plans", secret, JSON_TYPE, "{\"id\":\"rbac-nobody-plan\"}")
                        .statusCode())
                .isEqualTo(403);
        assertThat(call("GET", "/api/v1/watch?types=task&timeoutSeconds=1", secret, null, null)
                        .statusCode())
                .isEqualTo(403);
        assertThat(call("GET", "/api/v1/audit", secret, null, null).statusCode())
                .isEqualTo(403);
        // Authentication still applies: the key is valid, the whoami answer is 200 with no rules.
        JsonNode whoami =
                JSON.readTree(call("GET", "/api/v1/whoami", secret, null, null).body());
        assertThat(whoami.get("principal").stringValue()).isEqualTo("service-account:rbac-nobody");
        assertThat(whoami.get("rules")).isEmpty();
    }

    @Test
    void bindingGrantsOnlyTheRuleVerbsAndTypes() throws Exception {
        String secret = keyFor("rbac-reader");
        role("rbac-reader-role", "[{\"types\":[\"task\"],\"verbs\":[\"get\",\"list\"]}]");
        bind("rbac-reader-binding", "rbac-reader", "rbac-reader-role");

        assertThat(call("GET", TASKS, secret, null, null).statusCode()).isEqualTo(200);
        assertThat(call("POST", TASKS, secret, JSON_TYPE, "{\"title\":\"not-allowed\"}")
                        .statusCode())
                .isEqualTo(403);
        assertThat(call("GET", ROLES, secret, null, null).statusCode()).isEqualTo(403);
    }

    @Test
    void whoamiShowsTheEffectiveRules() throws Exception {
        String secret = keyFor("rbac-whoami");
        role("rbac-whoami-role", "[{\"types\":[\"task\",\"comment\"],\"verbs\":[\"get\",\"watch\"]}]");
        bind("rbac-whoami-binding", "rbac-whoami", "rbac-whoami-role");

        JsonNode whoami =
                JSON.readTree(call("GET", "/api/v1/whoami", secret, null, null).body());
        assertThat(whoami.get("kind").stringValue()).isEqualTo("service-account");
        assertThat(whoami.get("breakGlass").asBoolean()).isFalse();
        JsonNode rule = whoami.get("rules").get(0);
        assertThat(rule.get("types")).hasSize(2);
        assertThat(rule.get("verbs")).hasSize(2);
    }

    @Test
    void securityTypesNeedManageSecurityOnTopOfTheWriteVerb() throws Exception {
        String secret = keyFor("rbac-security");
        role("rbac-binder-role", "[{\"types\":[\"role-binding\"],\"verbs\":[\"create\"]}]");
        bind("rbac-binder-binding", "rbac-security", "rbac-binder-role");
        String newBinding =
                "{\"id\":\"rbac-security-extra\",\"subjects\":[{\"kind\":\"service-account\",\"name\":\"rbac-security\"}],"
                        + "\"roleRef\":\"rbac-binder-role\"}";

        assertThat(call("POST", BINDINGS, secret, JSON_TYPE, newBinding).statusCode())
                .isEqualTo(403);

        role("rbac-manage-role", "[{\"types\":[\"role-binding\"],\"verbs\":[\"manage-security\"]}]");
        bind("rbac-manage-binding", "rbac-security", "rbac-manage-role");
        assertThat(call("POST", BINDINGS, secret, JSON_TYPE, newBinding).statusCode())
                .isEqualTo(201);
    }

    @Test
    void watchDropsTypesThePrincipalMayNotWatchAndRefusesWhenNoneLeft() throws Exception {
        String secret = keyFor("rbac-watcher");
        role("rbac-watcher-role", "[{\"types\":[\"task\"],\"verbs\":[\"watch\"]}]");
        bind("rbac-watcher-binding", "rbac-watcher", "rbac-watcher-role");

        assertThat(call("GET", "/api/v1/watch?types=api-key&timeoutSeconds=1", secret, null, null)
                        .statusCode())
                .isEqualTo(403);
        assertThat(call("GET", "/api/v1/watch?types=task,api-key&timeoutSeconds=1", secret, null, null)
                        .statusCode())
                .isEqualTo(200);
    }

    @Test
    void everyPlanListNeedsTheListVerbOnTheType() throws Exception {
        ensurePlan("rbac-every-a");
        ensurePlan("rbac-every-b");
        for (String plan : new String[] {"rbac-every-a", "rbac-every-b"}) {
            assertThat(admin(
                                    "POST",
                                    "/api/v1/plans/" + plan + "/task",
                                    JSON_TYPE,
                                    "{\"title\":\"every plan\",\"spec\":\"s\"}")
                            .statusCode())
                    .isEqualTo(201);
        }
        String secret = keyFor("rbac-every");
        assertThat(call("GET", "/api/v1/resources/task", secret, null, null).statusCode())
                .isEqualTo(403);
        role("rbac-every-role", "[{\"types\":[\"task\"],\"verbs\":[\"list\"]}]");
        bind("rbac-every-binding", "rbac-every", "rbac-every-role");

        HttpResponse<String> listed = call("GET", "/api/v1/resources/task?limit=500", secret, null, null);
        assertThat(listed.statusCode()).isEqualTo(200);
        assertThat(JSON.readTree(listed.body())
                        .get("items")
                        .valueStream()
                        .map(item -> item.get("plan").stringValue()))
                .contains("rbac-every-a", "rbac-every-b");
        assertThat(call("GET", "/api/v1/resources/role", secret, null, null).statusCode())
                .isEqualTo(403);
        assertThat(admin("GET", "/api/v1/resources/no-such-type", null, null).statusCode())
                .isEqualTo(404);
        assertThat(admin("GET", "/api/v1/resources/task?limit=0", null, null).statusCode())
                .isEqualTo(400);
        assertThat(admin("GET", "/api/v1/resources/task?fieldSelector=nope%3Dx", null, null)
                        .statusCode())
                .isEqualTo(400);
    }

    /**
     * Deletes every role binding, so the context is discarded afterwards: otherwise the built-in operators lose their
     * bindings and the tests sharing this context fail depending on their order.
     */
    @Test
    @DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_EACH_TEST_METHOD)
    void breakGlassAdminKeepsAccessWithAllBindingsDeleted() throws Exception {
        String secret = keyFor("rbac-bystander");
        role("rbac-bystander-role", "[{\"types\":[\"*\"],\"verbs\":[\"*\"]}]");
        bind("rbac-bystander-binding", "rbac-bystander", "rbac-bystander-role");
        assertThat(call("GET", TASKS, secret, null, null).statusCode()).isEqualTo(200);

        JsonNode bindings =
                JSON.readTree(admin("GET", BINDINGS + "?limit=500", null, null).body());
        for (JsonNode binding : bindings.get("items")) {
            String id = binding.get("id").stringValue();
            assertThat(admin("DELETE", BINDINGS + "/" + id, null, null).statusCode())
                    .isEqualTo(200);
        }

        assertThat(call("GET", TASKS, secret, null, null).statusCode()).isEqualTo(403);
        assertThat(admin("GET", TASKS, null, null).statusCode()).isEqualTo(200);
        JsonNode whoami =
                JSON.readTree(admin("GET", "/api/v1/whoami", null, null).body());
        assertThat(whoami.get("breakGlass").asBoolean()).isTrue();
    }
}
