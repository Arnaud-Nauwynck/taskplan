package org.taskplan.server.api;

import static org.assertj.core.api.Assertions.assertThat;

import com.sun.net.httpserver.HttpServer;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpResponse.BodyHandlers;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import org.taskplan.server.TestDataDir;

/** The secret of a webhook subscription and the hash of an API key appear on no path that leaves the server. */
@SpringBootTest(webEnvironment = WebEnvironment.RANDOM_PORT, properties = "taskplan.watch.heartbeat=200ms")
@Timeout(60)
class SecretRedactionApiTest extends HttpApiTest {

    private static final String FIRST = "FIRST-SECRET-0123456789";
    private static final String SECOND = "SECOND-SECRET-0123456789";
    private static final String ROOT = "/api/v1/plans/root/";

    private String createSubscription(String id) throws IOException, InterruptedException {
        HttpResponse<String> created = send(
                "POST",
                ROOT + "webhook-subscription",
                JSON_TYPE,
                null,
                "{\"id\":\"" + id + "\",\"url\":\"http://127.0.0.1:9/x\",\"active\":false,\"types\":[\"task\"],"
                        + "\"secret\":\"" + FIRST + "\"}");
        assertThat(created.statusCode()).as(created.body()).isEqualTo(201);
        assertThat(created.body()).contains("\"secretSet\":true").doesNotContain(FIRST);
        return ROOT + "webhook-subscription/" + id;
    }

    private void createKey(String id) throws IOException, InterruptedException {
        assertThat(send("POST", ROOT + "service-account", JSON_TYPE, null, "{\"id\":\"" + id + "\"}")
                        .statusCode())
                .isEqualTo(201);
        assertThat(send(
                                "POST",
                                ROOT + "api-key",
                                JSON_TYPE,
                                null,
                                "{\"id\":\"" + id + "\",\"serviceAccount\":\"" + id + "\"}")
                        .statusCode())
                .isEqualTo(201);
    }

    private BufferedReader watch(String type, String query) throws IOException, InterruptedException {
        HttpRequest request = HttpRequest.newBuilder(
                        URI.create("http://localhost:" + port + ROOT + type + "?watch=true" + query))
                .header("Authorization", "Bearer " + TestDataDir.ADMIN_TOKEN)
                .build();
        HttpResponse<java.io.InputStream> response =
                HttpClient.newHttpClient().send(request, BodyHandlers.ofInputStream());
        assertThat(response.statusCode()).isEqualTo(200);
        return new BufferedReader(new InputStreamReader(response.body(), StandardCharsets.UTF_8));
    }

    /** The next event line of the resource {@code id}. */
    private static String next(BufferedReader lines, String event, String id) throws IOException {
        while (true) {
            String line = lines.readLine();
            assertThat(line).as("stream ended").isNotNull();
            if (line.contains("\"event\":\"" + event + "\"") && line.contains("\"id\":\"" + id + "\"")) {
                return line;
            }
        }
    }

    @Test
    void liveAndInitialWatchEventsShowNoSecret() throws Exception {
        try (BufferedReader live = watch("webhook-subscription", "")) {
            String path = createSubscription("red-watch");
            assertThat(send("PATCH", path, PATCH_TYPE, null, "{\"secret\":\"" + SECOND + "\"}")
                            .statusCode())
                    .isEqualTo(200);
            try (BufferedReader initial = watch("webhook-subscription", "&sendInitialEvents=true")) {
                assertThat(next(initial, "ADDED", "red-watch"))
                        .contains("\"secretSet\":true")
                        .doesNotContain(SECOND);
            }
            assertThat(send("DELETE", path, null, null, null).statusCode()).isEqualTo(200);
            for (String event : List.of("ADDED", "MODIFIED", "DELETED")) {
                assertThat(next(live, event, "red-watch"))
                        .contains("\"secretSet\":true")
                        .doesNotContain(FIRST, SECOND);
            }
        }
        try (BufferedReader live = watch("api-key", "")) {
            createKey("red-watch-key");
            assertThat(next(live, "ADDED", "red-watch-key")).contains("prefix").doesNotContain("secretHash");
        }
    }

    @Test
    void auditRecordsShowNoSecret() throws Exception {
        String path = createSubscription("red-audit");
        assertThat(send("PATCH", path, PATCH_TYPE, null, "{\"secret\":\"" + SECOND + "\"}")
                        .statusCode())
                .isEqualTo(200);
        assertThat(send("DELETE", path, null, null, null).statusCode()).isEqualTo(200);
        createKey("red-audit-key");

        String subscription = send("GET", "/api/v1/audit?type=webhook-subscription&id=red-audit", null, null, null)
                .body();
        assertThat(JSON.readTree(subscription).get("items")).hasSize(3);
        assertThat(subscription).contains("\"path\":\"/secret\"").doesNotContain(FIRST, SECOND);
        String key = send("GET", "/api/v1/audit?type=api-key&id=red-audit-key", null, null, null)
                .body();
        assertThat(JSON.readTree(key).get("items")).isNotEmpty();
        assertThat(key).contains("prefix").doesNotContain("secretHash");
    }

    @Test
    void admissionWebhooksReceiveNoSecretAndTheStoredOneIsKept() throws Exception {
        List<String> received = new CopyOnWriteArrayList<>();
        HttpServer hook = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        hook.createContext("/", exchange -> {
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            received.add(body);
            byte[] reply = ("{\"uid\":" + JSON.readTree(body).get("uid") + ",\"allowed\":true}")
                    .getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, reply.length);
            exchange.getResponseBody().write(reply);
            exchange.close();
        });
        hook.start();
        String hookPath = ROOT + "admission-hook/red-hook";
        try {
            HttpResponse<String> registered = send(
                    "POST",
                    ROOT + "admission-hook",
                    JSON_TYPE,
                    null,
                    "{\"id\":\"red-hook\",\"mode\":\"validating\",\"failurePolicy\":\"fail\","
                            + "\"match\":{\"types\":[\"webhook-subscription\"],\"verbs\":[\"create\",\"patch\"]},"
                            + "\"webhook\":{\"url\":\"http://127.0.0.1:"
                            + hook.getAddress().getPort() + "/\"}}");
            assertThat(registered.statusCode()).as(registered.body()).isEqualTo(201);

            String path = createSubscription("red-admission");
            HttpResponse<String> patched =
                    send("PATCH", path, PATCH_TYPE, null, "{\"active\":false,\"events\":[\"ADDED\"]}");
            assertThat(patched.statusCode()).as(patched.body()).isEqualTo(200);
            assertThat(patched.body()).contains("\"secretSet\":true");
        } finally {
            send("DELETE", hookPath, null, null, null);
            hook.stop(0);
        }
        assertThat(received).hasSize(2);
        assertThat(received)
                .allSatisfy(
                        body -> assertThat(body).contains("\"secretSet\":true").doesNotContain(FIRST));
    }

    @Test
    void deliveriesAreStillSignedWithTheStoredSecret() throws Exception {
        List<String> signatures = new CopyOnWriteArrayList<>();
        HttpServer receiver = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        receiver.createContext("/", exchange -> {
            exchange.getRequestBody().readAllBytes();
            signatures.add(String.valueOf(exchange.getRequestHeaders().getFirst("Taskplan-Signature")));
            exchange.sendResponseHeaders(204, -1);
            exchange.close();
        });
        receiver.start();
        String path = ROOT + "webhook-subscription/red-signed";
        try {
            HttpResponse<String> created = send(
                    "POST",
                    ROOT + "webhook-subscription",
                    JSON_TYPE,
                    null,
                    "{\"id\":\"red-signed\",\"types\":[\"comment\",\"task\"],\"secret\":\"" + FIRST + "\","
                            + "\"url\":\"http://127.0.0.1:"
                            + receiver.getAddress().getPort() + "/\"}");
            assertThat(created.statusCode()).as(created.body()).isEqualTo(201);
            long deadline = System.nanoTime() + java.time.Duration.ofSeconds(30).toNanos();
            while (signatures.isEmpty() && System.nanoTime() < deadline) {
                createDay("root", "task", "{\"title\":\"signed\",\"spec\":\"s\"}");
                Thread.sleep(500);
            }
        } finally {
            send("DELETE", path, null, null, null);
            receiver.stop(0);
        }
        assertThat(signatures).isNotEmpty().allMatch(signature -> signature.startsWith("sha256="));
    }

    @Test
    void secretsCannotBeQueried() throws Exception {
        for (String query : List.of("fieldSelector=secret%3Dx", "sort=secret", "aggregate=count&groupBy=secret")) {
            assertThat(send("GET", ROOT + "webhook-subscription?" + query, null, null, null)
                            .statusCode())
                    .as(query)
                    .isEqualTo(400);
        }
        for (String query :
                List.of("fieldSelector=secretHash%3Dx", "sort=secretHash", "aggregate=count&groupBy=secretHash")) {
            assertThat(send("GET", ROOT + "api-key?" + query, null, null, null).statusCode())
                    .as(query)
                    .isEqualTo(400);
        }
    }
}
