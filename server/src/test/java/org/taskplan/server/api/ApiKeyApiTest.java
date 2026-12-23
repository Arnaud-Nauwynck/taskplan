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

/** Service accounts and API keys over HTTP: the secret is shown once, keys authenticate, revoked keys are rejected. */
@SpringBootTest(webEnvironment = WebEnvironment.RANDOM_PORT)
class ApiKeyApiTest extends HttpApiTest {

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

    /** Creates a service account and a key for it; returns the key's create response. */
    private JsonNode createKey(String account, String key) throws Exception {
        assertThat(admin("POST", "/api/v1/plans/root/service-account", JSON_TYPE, "{\"id\":\"" + account + "\"}")
                        .statusCode())
                .isIn(201, 409);
        HttpResponse<String> created = admin(
                "POST",
                "/api/v1/plans/root/api-key",
                JSON_TYPE,
                "{\"id\":\"" + key + "\",\"serviceAccount\":\"" + account + "\"}");
        assertThat(created.statusCode()).isEqualTo(201);
        return JSON.readTree(created.body());
    }

    @Test
    void secretIsReturnedOnceAndNeverByReadsOrLists() throws Exception {
        JsonNode created = createKey("sa-once", "key-once");
        String secret = created.get("secret").stringValue();
        assertThat(secret).startsWith("tp_").hasSize(46);
        assertThat(created.get("secretHash")).isNull();

        JsonNode read = JSON.readTree(
                admin("GET", "/api/v1/plans/root/api-key/key-once", null, null).body());
        assertThat(read.get("secret")).isNull();
        assertThat(read.get("secretHash")).isNull();
        assertThat(read.get("prefix").stringValue()).isEqualTo(secret.substring(0, 11));
        assertThat(read.get("serviceAccount").stringValue()).isEqualTo("sa-once");

        String list = admin("GET", "/api/v1/plans/root/api-key", null, null).body();
        assertThat(list).doesNotContain("secretHash").doesNotContain(secret);
    }

    @Test
    void keyAuthenticatesAsItsServiceAccountAndRevokedKeysAreRejected() throws Exception {
        String secret = createKey("sa-auth", "key-auth").get("secret").stringValue();
        // A key authenticates but is denied until a binding grants it something (default deny).
        assertThat(call("POST", "/api/v1/plans", secret, JSON_TYPE, "{\"id\":\"ak-denied\"}")
                        .statusCode())
                .isEqualTo(403);
        assertThat(admin(
                                "POST",
                                "/api/v1/plans/root/role",
                                JSON_TYPE,
                                "{\"id\":\"sa-auth-planner\",\"rules\":[{\"types\":[\"plan\"],\"verbs\":[\"create\"]}]}")
                        .statusCode())
                .isIn(201, 409);
        assertThat(admin(
                                "POST",
                                "/api/v1/plans/root/role-binding",
                                JSON_TYPE,
                                "{\"id\":\"sa-auth-planner\",\"subjects\":[{\"kind\":\"service-account\",\"name\":\"sa-auth\"}],"
                                        + "\"roleRef\":\"sa-auth-planner\"}")
                        .statusCode())
                .isIn(201, 409);

        HttpResponse<String> write = call("POST", "/api/v1/plans", secret, JSON_TYPE, "{\"id\":\"ak-writes\"}");
        assertThat(write.statusCode()).isEqualTo(201);
        assertThat(JSON.readTree(write.body()).get("createdBy").stringValue()).isEqualTo("service-account:sa-auth");

        assertThat(admin("DELETE", "/api/v1/plans/root/api-key/key-auth", null, null)
                        .statusCode())
                .isEqualTo(200);
        assertThat(call("GET", "/api/v1/info", secret, null, null).statusCode()).isEqualTo(401);
    }

    @Test
    void wrongSecretAndKeyOfDeletedServiceAccountAreRejected() throws Exception {
        String secret = createKey("sa-wrong", "key-wrong").get("secret").stringValue();
        char last = secret.charAt(secret.length() - 1);
        String altered = secret.substring(0, secret.length() - 1) + (last == 'a' ? 'b' : 'a');
        assertThat(call("GET", "/api/v1/info", altered, null, null).statusCode())
                .isEqualTo(401);
        assertThat(call("GET", "/api/v1/info", "tp_unknown-secret-value", null, null)
                        .statusCode())
                .isEqualTo(401);

        assertThat(admin("DELETE", "/api/v1/plans/root/service-account/sa-wrong", null, null)
                        .statusCode())
                .isEqualTo(200);
        assertThat(call("GET", "/api/v1/info", secret, null, null).statusCode()).isEqualTo(401);
    }

    @Test
    void expiredKeyIsRejected() throws Exception {
        createKey("sa-expiry", "key-expiry-holder");
        String expire = java.time.Instant.now().plusSeconds(2).toString();
        HttpResponse<String> created = admin(
                "POST",
                "/api/v1/plans/root/api-key",
                JSON_TYPE,
                "{\"id\":\"key-expiring\",\"serviceAccount\":\"sa-expiry\",\"expireTime\":\"" + expire + "\"}");
        assertThat(created.statusCode()).isEqualTo(201);
        String secret = JSON.readTree(created.body()).get("secret").stringValue();
        assertThat(call("GET", "/api/v1/info", secret, null, null).statusCode()).isEqualTo(200);

        Thread.sleep(2500);
        assertThat(call("GET", "/api/v1/info", secret, null, null).statusCode()).isEqualTo(401);
    }

    @Test
    void keyNeedsAnExistingServiceAccount() throws Exception {
        HttpResponse<String> response = admin(
                "POST",
                "/api/v1/plans/root/api-key",
                JSON_TYPE,
                "{\"id\":\"key-orphan\",\"serviceAccount\":\"no-such-account\"}");
        assertThat(response.statusCode()).isEqualTo(400);
    }

    @Test
    void serverFieldsCannotBeChangedByClients() throws Exception {
        createKey("sa-fields", "key-fields");
        HttpResponse<String> patch =
                admin("PATCH", "/api/v1/plans/root/api-key/key-fields", PATCH_TYPE, "{\"secretHash\":\"forged\"}");
        assertThat(patch.statusCode()).isEqualTo(400);

        JsonNode current = JSON.readTree(admin("GET", "/api/v1/plans/root/api-key/key-fields", null, null)
                .body());
        String version = current.get("version").toString();
        String replace = "{\"version\":" + version + ",\"serviceAccount\":\"sa-fields\",\"secretHash\":\"forged\"}";
        assertThat(admin("PUT", "/api/v1/plans/root/api-key/key-fields", JSON_TYPE, replace)
                        .statusCode())
                .isEqualTo(200);
        String stored = admin("GET", "/api/v1/plans/root/api-key/key-fields", null, null)
                .body();
        assertThat(stored).doesNotContain("forged");
    }

    /** Creates a role with one rule on plans, and binds it to the service account under the role's name. */
    private void bindPlanRole(String account, String role, String verbs) throws Exception {
        assertThat(admin(
                                "POST",
                                "/api/v1/plans/root/role",
                                JSON_TYPE,
                                "{\"id\":\"" + role + "\",\"rules\":[{\"types\":[\"plan\"],\"verbs\":[" + verbs
                                        + "]}]}")
                        .statusCode())
                .isEqualTo(201);
        assertThat(admin(
                                "POST",
                                "/api/v1/plans/root/role-binding",
                                JSON_TYPE,
                                "{\"id\":\"" + role + "\",\"subjects\":[{\"kind\":\"service-account\",\"name\":\""
                                        + account + "\"}],\"roleRef\":\"" + role + "\"}")
                        .statusCode())
                .isEqualTo(201);
    }

    private HttpResponse<String> postKey(String key, String account, String members) throws Exception {
        return admin(
                "POST",
                "/api/v1/plans/root/api-key",
                JSON_TYPE,
                "{\"id\":\"" + key + "\",\"serviceAccount\":\"" + account + "\"," + members + "}");
    }

    private int createPlan(String token, String id) throws Exception {
        return call("POST", "/api/v1/plans", token, JSON_TYPE, "{\"id\":\"" + id + "\"}")
                .statusCode();
    }

    @Test
    void keyRestrictedToRolesGetsOnlyThoseBindings() throws Exception {
        String full = createKey("sa-scoped", "key-full").get("secret").stringValue();
        bindPlanRole("sa-scoped", "scoped-reader", "\"get\",\"list\"");
        bindPlanRole("sa-scoped", "scoped-writer", "\"create\",\"get\",\"list\"");
        // a role the account is not bound to adds nothing to a key that lists it
        assertThat(admin(
                                "POST",
                                "/api/v1/plans/root/role",
                                JSON_TYPE,
                                "{\"id\":\"scoped-unbound\",\"rules\":[{\"types\":[\"*\"],\"verbs\":[\"*\"]}]}")
                        .statusCode())
                .isEqualTo(201);
        HttpResponse<String> created =
                postKey("key-reader", "sa-scoped", "\"roles\":[\"scoped-reader\",\"scoped-unbound\"]");
        assertThat(created.statusCode()).isEqualTo(201);
        String reader = JSON.readTree(created.body()).get("secret").stringValue();
        String none = JSON.readTree(
                        postKey("key-none", "sa-scoped", "\"roles\":[]").body())
                .get("secret")
                .stringValue();

        assertThat(call("GET", "/api/v1/plans", reader, null, null).statusCode())
                .isEqualTo(200);
        assertThat(createPlan(reader, "ak-scoped-denied")).isEqualTo(403);
        assertThat(call("GET", "/api/v1/plans", none, null, null).statusCode()).isEqualTo(403);
        assertThat(createPlan(full, "ak-scoped-full")).isEqualTo(201);
        assertThat(call("GET", "/api/v1/whoami", reader, null, null).body()).doesNotContain("create");

        // a token issued with the key stays within the key's roles, also after the bindings change
        String overreach = "{\"rules\":[{\"types\":[\"plan\"],\"verbs\":[\"create\"]}]}";
        assertThat(call("POST", "/api/v1/tokens", reader, JSON_TYPE, overreach).statusCode())
                .isEqualTo(403);
        HttpResponse<String> issued = call("POST", "/api/v1/tokens", reader, JSON_TYPE, "{}");
        assertThat(issued.statusCode()).isEqualTo(201);
        String token = JSON.readTree(issued.body()).get("token").stringValue();
        assertThat(call("GET", "/api/v1/plans", token, null, null).statusCode()).isEqualTo(200);
        assertThat(createPlan(token, "ak-scoped-token")).isEqualTo(403);
        assertThat(admin("DELETE", "/api/v1/plans/root/role-binding/scoped-reader", null, null)
                        .statusCode())
                .isEqualTo(200);
        assertThat(call("GET", "/api/v1/plans", token, null, null).statusCode()).isEqualTo(403);
        assertThat(call("GET", "/api/v1/plans", reader, null, null).statusCode())
                .isEqualTo(403);
    }

    @Test
    void aRestrictedKeyCannotWriteAKeyLessRestrictedThanItself() throws Exception {
        createKey("sa-escalate", "key-escalate-first");
        assertThat(admin(
                                "POST",
                                "/api/v1/plans/root/role",
                                JSON_TYPE,
                                "{\"id\":\"escalate-keys\",\"rules\":[{\"types\":[\"api-key\"],\"verbs\":"
                                        + "[\"create\",\"patch\",\"manage-security\"]}]}")
                        .statusCode())
                .isEqualTo(201);
        assertThat(admin(
                                "POST",
                                "/api/v1/plans/root/role-binding",
                                JSON_TYPE,
                                "{\"id\":\"escalate-keys\",\"subjects\":[{\"kind\":\"service-account\",\"name\":"
                                        + "\"sa-escalate\"}],\"roleRef\":\"escalate-keys\"}")
                        .statusCode())
                .isEqualTo(201);
        HttpResponse<String> restricted = postKey("key-restricted", "sa-escalate", "\"roles\":[\"escalate-keys\"]");
        String secret = JSON.readTree(restricted.body()).get("secret").stringValue();
        String keys = "/api/v1/plans/root/api-key";

        // neither lifting its own restriction nor creating an unrestricted or wider key
        assertThat(call("PATCH", keys + "/key-restricted", secret, PATCH_TYPE, "{\"roles\":null}")
                        .statusCode())
                .isEqualTo(403);
        assertThat(call("POST", keys, secret, JSON_TYPE, "{\"id\":\"key-free\",\"serviceAccount\":\"sa-escalate\"}")
                        .statusCode())
                .isEqualTo(403);
        assertThat(call(
                                "POST",
                                keys,
                                secret,
                                JSON_TYPE,
                                "{\"id\":\"key-wide\",\"serviceAccount\":\"sa-escalate\",\"roles\":[\"admin\"]}")
                        .statusCode())
                .isEqualTo(403);
        assertThat(call(
                                "POST",
                                keys,
                                secret,
                                JSON_TYPE,
                                "{\"id\":\"key-narrow\",\"serviceAccount\":\"sa-escalate\",\"roles\":[]}")
                        .statusCode())
                .isEqualTo(201);
    }

    @Test
    void keyRolesMustNameExistingRoles() throws Exception {
        createKey("sa-roles", "key-roles");
        assertThat(postKey("key-bad-role", "sa-roles", "\"roles\":[\"no-such-role\"]")
                        .statusCode())
                .isEqualTo(400);
        assertThat(admin("PATCH", "/api/v1/plans/root/api-key/key-roles", PATCH_TYPE, "{\"roles\":[\"no-such-role\"]}")
                        .statusCode())
                .isEqualTo(400);
        // neither a mistyped value nor a mistyped member name may leave a key unrestricted
        assertThat(postKey("key-bad-shape", "sa-roles", "\"roles\":\"viewer\"").statusCode())
                .isEqualTo(422);
        assertThat(postKey("key-bad-name", "sa-roles", "\"role\":[\"viewer\"]").statusCode())
                .isEqualTo(422);
    }

    @Test
    void replaceKeepsTheSecretOfTheKey() throws Exception {
        String secret = createKey("sa-keep", "key-keep").get("secret").stringValue();
        JsonNode current = JSON.readTree(
                admin("GET", "/api/v1/plans/root/api-key/key-keep", null, null).body());
        String replace = "{\"version\":" + current.get("version").toString()
                + ",\"serviceAccount\":\"sa-keep\",\"labels\":{\"team\":\"ci\"}}";
        assertThat(admin("PUT", "/api/v1/plans/root/api-key/key-keep", JSON_TYPE, replace)
                        .statusCode())
                .isEqualTo(200);
        assertThat(call("GET", "/api/v1/info", secret, null, null).statusCode()).isEqualTo(200);
    }
}
