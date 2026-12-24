package org.taskplan.server.api;

import static org.assertj.core.api.Assertions.assertThat;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse;
import java.net.http.HttpResponse.BodyHandlers;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import org.taskplan.server.TestDataDir;

/** The plan a webhook subscription watches, who may write one, and which URLs it accepts (PRD.md, D13). */
@SpringBootTest(webEnvironment = WebEnvironment.RANDOM_PORT)
@Timeout(90)
class WebhookSubscriptionApiTest extends HttpApiTest {

    private static final String ROOT = "/api/v1/plans/root/";

    private static String subscriptions(String plan) {
        return "/api/v1/plans/" + plan + "/webhook-subscription";
    }

    private static String body(String id, String url, String types) {
        return "{\"id\":\"" + id + "\",\"url\":\"" + url + "\",\"types\":" + types + "}";
    }

    private HttpResponse<String> create(String plan, String body) throws Exception {
        return send("POST", subscriptions(plan), JSON_TYPE, null, body);
    }

    private HttpResponse<String> call(String method, String path, String token, String contentType, String body)
            throws IOException, InterruptedException {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                .method(method, BodyPublishers.ofString(body))
                .header("Authorization", "Bearer " + token)
                .header("Content-Type", contentType);
        return HttpClient.newHttpClient().send(request.build(), BodyHandlers.ofString());
    }

    @Test
    void deliversOnlyTheChangesOfItsPlanAndSubPlans() throws Exception {
        for (String plan : List.of("whs", "whs.sub", "whs-other")) {
            ensurePlan(plan);
        }
        List<String> received = new CopyOnWriteArrayList<>();
        HttpServer receiver = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        receiver.createContext("/", exchange -> {
            var event = JSON.readTree(exchange.getRequestBody().readAllBytes());
            received.add(event.path("key").path("plan").stringValue());
            exchange.sendResponseHeaders(204, -1);
            exchange.close();
        });
        receiver.start();
        String url = "http://127.0.0.1:" + receiver.getAddress().getPort() + "/";
        try {
            // ADDED only: the ready operator modifies each new task too
            HttpResponse<String> created = create("whs", body("scoped", url, "[\"task\"],\"events\":[\"ADDED\"]"));
            assertThat(created.statusCode()).as(created.body()).isEqualTo(201);
            // the last task is inside the scope: once it arrives, the earlier ones were all considered
            for (String plan : List.of("whs-other", "root", "whs", "whs.sub")) {
                createDay(plan, "task", "{\"title\":\"hooked\",\"spec\":\"s\"}");
            }
            long deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
            while (!received.contains("whs.sub") && System.nanoTime() < deadline) {
                Thread.sleep(100);
            }
        } finally {
            send("DELETE", subscriptions("whs") + "/scoped", null, null, null);
            receiver.stop(0);
        }
        assertThat(received).containsExactly("whs", "whs.sub");
    }

    @Test
    void planIsTheSystemFieldAndCannotBeSent() throws Exception {
        HttpResponse<String> refused =
                create("root", "{\"id\":\"whs-plan\",\"url\":\"https://h/x\",\"types\":[\"task\"],\"plan\":\"root\"}");
        assertThat(refused.statusCode()).isEqualTo(400);
    }

    @Test
    void acceptsHttpsAndLoopbackHttpOnly() throws Exception {
        ensurePlan("whs-url");
        int n = 0;
        for (String url :
                List.of("https://hooks.example.com/x", "http://localhost:9/x", "http://127.0.0.1", "http://[::1]:9/")) {
            HttpResponse<String> accepted = create("whs-url", body("ok-" + n++, url, "[\"task\"]"));
            assertThat(accepted.statusCode()).as(url + " " + accepted.body()).isEqualTo(201);
        }
        for (String url : List.of(
                "http://hooks.example.com/x",
                "http://localhost.example.com/x",
                "http://localhost:80@example.com/x",
                "http://127.0.0.10/x",
                "ftp://localhost/x")) {
            assertThat(create("whs-url", body("no", url, "[\"task\"]")).statusCode())
                    .as(url)
                    .isEqualTo(422);
        }
    }

    @Test
    void refusesARootScopedTypeOutsideTheRootPlan() throws Exception {
        ensurePlan("whs-scope");
        assertThat(create("whs-scope", body("root-type", "https://h/x", "[\"service-account\"]"))
                        .statusCode())
                .isEqualTo(400);
    }

    @Test
    void writingNeedsThePermissionToWatchTheTypes() throws Exception {
        ensurePlan("whs-rbac");
        assertThat(send("POST", ROOT + "service-account", JSON_TYPE, null, "{\"id\":\"whs-writer\"}")
                        .statusCode())
                .isEqualTo(201);
        HttpResponse<String> key = send(
                "POST", ROOT + "api-key", JSON_TYPE, null, "{\"id\":\"whs-writer\",\"serviceAccount\":\"whs-writer\"}");
        assertThat(key.statusCode()).isEqualTo(201);
        String secret = JSON.readTree(key.body()).get("secret").stringValue();
        String rules = "[{\"types\":[\"webhook-subscription\"],\"verbs\":[\"get\",\"create\",\"update\",\"patch\"]},"
                + "{\"types\":[\"task\"],\"verbs\":[\"watch\"]}]";
        assertThat(send("POST", ROOT + "role", JSON_TYPE, null, "{\"id\":\"whs-writer\",\"rules\":" + rules + "}")
                        .statusCode())
                .isEqualTo(201);
        assertThat(send(
                                "POST",
                                ROOT + "role-binding",
                                JSON_TYPE,
                                null,
                                "{\"id\":\"whs-writer\",\"subjects\":[{\"kind\":\"service-account\",\"name\":"
                                        + "\"whs-writer\"}],\"roleRef\":\"whs-writer\"}")
                        .statusCode())
                .isEqualTo(201);
        String path = subscriptions("whs-rbac");

        assertThat(call("POST", path, secret, JSON_TYPE, body("no", "https://h/x", "[\"task\",\"comment\"]"))
                        .statusCode())
                .isEqualTo(403);
        HttpResponse<String> created = call("POST", path, secret, JSON_TYPE, body("yes", "https://h/x", "[\"task\"]"));
        assertThat(created.statusCode()).as(created.body()).isEqualTo(201);
        assertThat(call("PATCH", path + "/yes", secret, PATCH_TYPE, "{\"types\":[\"comment\"]}")
                        .statusCode())
                .isEqualTo(403);
        long version = JSON.readTree(
                        send("GET", path + "/yes", null, null, null).body())
                .get("version")
                .asLong();
        String replacement = "{\"version\":" + version + ",\"url\":\"https://h/x\",\"types\":[\"comment\"]}";
        assertThat(call("PUT", path + "/yes", secret, JSON_TYPE, replacement).statusCode())
                .isEqualTo(403);

        // a token pinned to a plan would receive the events of the sub-plans, which it may not read
        HttpResponse<String> token = call(
                "POST",
                "/api/v1/tokens",
                TestDataDir.ADMIN_TOKEN,
                JSON_TYPE,
                "{\"constraints\":{\"plan\":\"whs-rbac\"}}");
        assertThat(token.statusCode()).as(token.body()).isIn(200, 201);
        String pinned = JSON.readTree(token.body()).get("token").stringValue();
        assertThat(call("POST", path, pinned, JSON_TYPE, body("pinned", "https://h/x", "[\"task\"]"))
                        .statusCode())
                .isEqualTo(403);
    }
}
