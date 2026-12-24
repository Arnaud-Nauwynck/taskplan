package org.taskplan.server.admission;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.taskplan.server.core.ApiExceptions.InvalidException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/** The webhook form of admission hooks against a local HTTP server: contract, timeout, circuit breaker, JSON Patch. */
class WebhookHookTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private HttpServer server;
    /** What the server answers next: status and body. Replaced by each test. */
    private final AtomicReference<Reply> reply = new AtomicReference<>(new Reply(200, "{}"));

    private final AtomicReference<String> lastBody = new AtomicReference<>();
    private final AtomicInteger calls = new AtomicInteger();
    private volatile long delayMillis;
    private volatile long bodyDelayMillis;

    record Reply(int status, String body) {}

    @BeforeEach
    void startServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/hook", exchange -> {
            calls.incrementAndGet();
            lastBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            if (delayMillis > 0) {
                try {
                    Thread.sleep(delayMillis);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                }
            }
            Reply current = reply.get();
            byte[] bytes = current.body().getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(current.status(), bytes.length);
            try (OutputStream out = exchange.getResponseBody()) {
                if (bodyDelayMillis > 0) {
                    out.flush();
                    try {
                        Thread.sleep(bodyDelayMillis);
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                    }
                }
                out.write(bytes);
            }
        });
        server.start();
    }

    @AfterEach
    void stopServer() {
        server.stop(0);
    }

    private String url() {
        return "http://127.0.0.1:" + server.getAddress().getPort() + "/hook";
    }

    private static AdmissionRequest request(String uid) {
        ObjectNode object = JSON.createObjectNode();
        object.put("title", "t");
        return new AdmissionRequest(
                uid, AdmissionRequest.Verb.CREATE, "task", "a.b", "t1", "alice", object, null, true);
    }

    private static WebhookConfig config(String url, String timeout) {
        return WebhookConfig.parse(JSON.readTree("{\"url\":\"" + url + "\",\"timeout\":\"" + timeout + "\"}"), "h");
    }

    @Test
    void sendsTheContractAndAllowsWhenTheHookAllows() {
        reply.set(new Reply(200, "{\"uid\":\"u1\",\"allowed\":true}"));
        WebhookClient client = new WebhookClient();

        AdmissionResponse response = client.call("a.b/h", config(url(), "2s"), request("u1"));

        assertThat(response.allowed()).isTrue();
        JsonNode sent = JSON.readTree(lastBody.get());
        assertThat(sent.get("uid").asString()).isEqualTo("u1");
        assertThat(sent.get("verb").asString()).isEqualTo("create");
        assertThat(sent.get("type").asString()).isEqualTo("task");
        assertThat(sent.get("plan").asString()).isEqualTo("a.b");
        assertThat(sent.get("id").asString()).isEqualTo("t1");
        assertThat(sent.get("user").asString()).isEqualTo("alice");
        assertThat(sent.get("object").get("title").asString()).isEqualTo("t");
        assertThat(sent.get("oldObject").isNull()).isTrue();
        assertThat(sent.get("dryRun").asBoolean()).isTrue();
    }

    @Test
    void denialCarriesTheHookCodeAndMessage() {
        reply.set(new Reply(200, "{\"uid\":\"u1\",\"allowed\":false,\"code\":422,\"message\":\"no title\"}"));

        AdmissionResponse response = new WebhookClient().call("h", config(url(), "2s"), request("u1"));

        assertThat(response.allowed()).isFalse();
        assertThat(response.code()).isEqualTo(422);
        assertThat(response.message()).isEqualTo("no title");
    }

    @Test
    void denialWithoutCodeIsForbidden() {
        reply.set(new Reply(200, "{\"uid\":\"u1\",\"allowed\":false}"));

        AdmissionResponse response = new WebhookClient().call("h", config(url(), "2s"), request("u1"));

        assertThat(response.code()).isEqualTo(403);
    }

    @Test
    void mutatingHookReturnsItsJsonPatch() {
        reply.set(new Reply(
                200,
                "{\"uid\":\"u1\",\"allowed\":true,\"patch\":[{\"op\":\"add\",\"path\":\"/labels\",\"value\":{}}]}"));

        AdmissionResponse response = new WebhookClient().call("h", config(url(), "2s"), request("u1"));

        assertThat(response.allowed()).isTrue();
        assertThat(response.patch()).hasSize(1);
        assertThat(response.patch().get(0).get("op").asString()).isEqualTo("add");
    }

    @Test
    void uidThatDoesNotEchoTheRequestFails() {
        reply.set(new Reply(200, "{\"uid\":\"other\",\"allowed\":true}"));

        assertThatThrownBy(() -> new WebhookClient().call("h", config(url(), "2s"), request("u1")))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("uid");
    }

    @Test
    void nonSuccessStatusAndBadBodyFail() {
        WebhookClient client = new WebhookClient();

        reply.set(new Reply(500, "{}"));
        assertThatThrownBy(() -> client.call("h", config(url(), "2s"), request("u1")))
                .hasMessageContaining("HTTP 500");

        reply.set(new Reply(200, "not json"));
        assertThatThrownBy(() -> client.call("h", config(url(), "2s"), request("u1")))
                .hasMessageContaining("not JSON");

        reply.set(new Reply(200, "{\"uid\":\"u1\"}"));
        assertThatThrownBy(() -> client.call("h", config(url(), "2s"), request("u1")))
                .hasMessageContaining("allowed");
    }

    @Test
    void slowHookTimesOut() {
        delayMillis = 1500;
        reply.set(new Reply(200, "{\"uid\":\"u1\",\"allowed\":true}"));

        long start = System.nanoTime();
        assertThatThrownBy(() -> new WebhookClient().call("h", config(url(), "300ms"), request("u1")))
                .isInstanceOf(IllegalStateException.class);
        assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofMillis(1400));
    }

    @Test
    void slowReplyBodyTimesOut() {
        bodyDelayMillis = 1500;
        reply.set(new Reply(200, "{\"uid\":\"u1\",\"allowed\":true}"));

        long start = System.nanoTime();
        assertThatThrownBy(() -> new WebhookClient().call("h", config(url(), "300ms"), request("u1")))
                .isInstanceOf(IllegalStateException.class)
                .hasRootCauseInstanceOf(HttpTimeoutException.class);
        assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofMillis(1400));
    }

    @Test
    void oversizedReplyFails() {
        String message = "x".repeat(WebhookClient.MAX_REPLY_BYTES);
        reply.set(new Reply(200, "{\"uid\":\"u1\",\"allowed\":true,\"message\":\"" + message + "\"}"));

        assertThatThrownBy(() -> new WebhookClient().call("h", config(url(), "5s"), request("u1")))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("larger than");
    }

    @Test
    void circuitOpensAfterRepeatedFailuresThenProbesAgain() {
        long[] now = {0};
        WebhookClient client = new WebhookClient(() -> now[0]);
        WebhookConfig config = config(url(), "2s");
        reply.set(new Reply(500, "{}"));

        for (int i = 0; i < WebhookClient.FAILURE_THRESHOLD; i++) {
            assertThatThrownBy(() -> client.call("h", config, request("u1"))).hasMessageContaining("HTTP 500");
        }
        int callsBefore = calls.get();
        assertThatThrownBy(() -> client.call("h", config, request("u1"))).hasMessageContaining("circuit open");
        assertThat(calls.get()).isEqualTo(callsBefore); // refused without calling the hook

        // after the open period one probe goes out; it succeeds and closes the circuit
        now[0] = WebhookClient.OPEN_FOR.toNanos();
        reply.set(new Reply(200, "{\"uid\":\"u1\",\"allowed\":true}"));
        assertThat(client.call("h", config, request("u1")).allowed()).isTrue();
        assertThat(client.call("h", config, request("u1")).allowed()).isTrue();
    }

    @Test
    void failedProbeOpensTheCircuitAgain() {
        long[] now = {0};
        WebhookClient client = new WebhookClient(() -> now[0]);
        WebhookConfig config = config(url(), "2s");
        reply.set(new Reply(500, "{}"));
        for (int i = 0; i < WebhookClient.FAILURE_THRESHOLD; i++) {
            assertThatThrownBy(() -> client.call("h", config, request("u1")));
        }

        now[0] = WebhookClient.OPEN_FOR.toNanos();
        assertThatThrownBy(() -> client.call("h", config, request("u1"))).hasMessageContaining("HTTP 500");
        assertThatThrownBy(() -> client.call("h", config, request("u1"))).hasMessageContaining("circuit open");
    }

    @Test
    void configParsesDefaultsAndRejectsOutOfRangeTimeouts() {
        WebhookConfig plain = WebhookConfig.parse(JSON.readTree("{\"url\":\"https://x.example/h\"}"), "h");
        assertThat(plain.timeout()).isEqualTo(Duration.ofSeconds(2));
        assertThat(plain.caBundle()).isNull();

        assertThat(config(url(), "500ms").timeout()).isEqualTo(Duration.ofMillis(500));
        assertThat(config(url(), "10s").timeout()).isEqualTo(Duration.ofSeconds(10));
        assertThatThrownBy(() -> config(url(), "11s")).isInstanceOf(InvalidException.class);
        assertThatThrownBy(() -> config(url(), "0s")).isInstanceOf(InvalidException.class);
        assertThatThrownBy(() -> config(url(), "2")).isInstanceOf(InvalidException.class);
        assertThatThrownBy(() -> WebhookConfig.parse(JSON.readTree("{\"url\":\"ftp://x/h\"}"), "h"))
                .isInstanceOf(InvalidException.class);
        assertThatThrownBy(() -> WebhookConfig.parse(JSON.readTree("{\"url\":\"/relative\"}"), "h"))
                .isInstanceOf(InvalidException.class);
    }

    @Test
    void caBundleMustHoldCertificates() {
        WebhookClient client = new WebhookClient();
        assertThatThrownBy(() -> client.prepare(
                        WebhookConfig.parse(JSON.readTree("{\"url\":\"https://x/h\",\"caBundle\":\"garbage\"}"), "h")))
                .isInstanceOf(InvalidException.class)
                .hasMessageContaining("caBundle");
    }

    @Test
    void remoteValidatingHooksRunInParallel() {
        // Two remote hooks each taking 400 ms: run one after the other they would take 800 ms.
        AdmissionHook slowA = remote("a", 400);
        AdmissionHook slowB = remote("b", 400);
        AdmissionChain chain = new AdmissionChain(List.of(slowA, slowB));

        long start = System.nanoTime();
        chain.admit(request("u1"), node -> {});
        assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofMillis(750));
    }

    private static AdmissionHook remote(String name, long millis) {
        return new AdmissionHook() {
            @Override
            public String name() {
                return name;
            }

            @Override
            public Phase phase() {
                return Phase.VALIDATING;
            }

            @Override
            public boolean remote() {
                return true;
            }

            @Override
            public AdmissionResponse review(AdmissionRequest request) {
                try {
                    Thread.sleep(millis);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                }
                return AdmissionResponse.allow();
            }
        };
    }
}
