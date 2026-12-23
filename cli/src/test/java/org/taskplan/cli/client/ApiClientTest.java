package org.taskplan.cli.client;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.io.StringWriter;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.taskplan.cli.config.ClientConfig;

class ApiClientTest {

    /** One request as seen by the fake server. */
    record Seen(String method, String path, String query, String body, Map<String, String> headers) {}

    private HttpServer server;
    private final List<Seen> seen = new CopyOnWriteArrayList<>();
    private int nextStatus;
    private String nextBody;
    private String nextContentType = "application/json";

    @BeforeEach
    void startServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            Map<String, String> headers = new java.util.TreeMap<>();
            exchange.getRequestHeaders().forEach((k, v) -> headers.put(k.toLowerCase(java.util.Locale.ROOT), v.get(0)));
            seen.add(new Seen(
                    exchange.getRequestMethod(),
                    exchange.getRequestURI().getPath(),
                    exchange.getRequestURI().getQuery(),
                    body,
                    headers));
            respond(exchange, nextStatus, nextBody);
        });
        server.start();
    }

    @AfterEach
    void stopServer() {
        server.stop(0);
    }

    private void respond(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body == null ? new byte[0] : body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", nextContentType);
        if (status == 204) {
            exchange.sendResponseHeaders(204, -1);
        } else {
            exchange.sendResponseHeaders(status, bytes.length == 0 ? -1 : bytes.length);
            if (bytes.length > 0) {
                try (OutputStream out = exchange.getResponseBody()) {
                    out.write(bytes);
                }
            }
        }
        exchange.close();
    }

    private String baseUrl() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    private ApiClient client(String token, String agent) {
        ClientConfig config = new ClientConfig(baseUrl(), token, agent, null, null);
        return ApiClient.create(config, Map.of());
    }

    private ApiResult reply(int status, String body) {
        nextStatus = status;
        nextBody = body;
        return client(null, null).send("GET", "/plans/p/task/t-1", null);
    }

    @Test
    void requestGoesToApiBasePathWithMethodAndBody() {
        nextStatus = 201;
        nextBody = "{\"id\":\"t-1\"}";

        ApiResult result = client(null, null).send("POST", "/plans/p/task", "{\"title\":\"x\"}");

        assertThat(result.status()).isEqualTo(201);
        assertThat(seen).hasSize(1);
        Seen request = seen.get(0);
        assertThat(request.method()).isEqualTo("POST");
        assertThat(request.path()).isEqualTo("/api/v1/plans/p/task");
        assertThat(request.body()).isEqualTo("{\"title\":\"x\"}");
        assertThat(request.headers()).containsEntry("content-type", "application/json");
    }

    @Test
    void bodyWithoutPrettyIsReturnedByteForByte() {
        String body = "{\"b\":1,  \"a\" : [ 2 ]}";

        ApiResult result = reply(200, body);

        assertThat(result.body()).isEqualTo(body);
    }

    @Test
    void sendsBearerTokenAgentAndUserAgent() {
        nextStatus = 200;
        nextBody = "{}";

        client("secret-token", "agent-7").send("GET", "/info", null);

        Map<String, String> headers = seen.get(0).headers();
        assertThat(headers).containsEntry("authorization", "Bearer secret-token");
        assertThat(headers).containsEntry("taskplan-agent", "agent-7");
        assertThat(headers.get("user-agent")).startsWith("taskplan/");
        assertThat(headers).doesNotContainKey("content-type");
    }

    @Test
    void omitsOptionalHeadersWhenUnset() {
        nextStatus = 200;
        nextBody = "{}";

        client(null, null).send("GET", "/info", null);

        assertThat(seen.get(0).headers()).doesNotContainKeys("authorization", "taskplan-agent");
    }

    @Test
    void explicitContentTypeIsSent() {
        nextStatus = 200;
        nextBody = "{}";

        client(null, null).send("PATCH", "/plans/p/task/t-1", "{}", "application/merge-patch+json");

        assertThat(seen.get(0).headers()).containsEntry("content-type", "application/merge-patch+json");
        assertThat(seen.get(0).method()).isEqualTo("PATCH");
    }

    @Test
    void statusesMapToExitCodes() {
        assertThat(exitFor(200, "{}")).isEqualTo(ExitCodes.OK);
        assertThat(exitFor(201, "{}")).isEqualTo(ExitCodes.OK);
        assertThat(exitFor(409, "{}")).isEqualTo(ExitCodes.CONFLICT);
        assertThat(exitFor(404, "{}")).isEqualTo(ExitCodes.NOT_FOUND);
        assertThat(exitFor(400, "{}")).isEqualTo(ExitCodes.INVALID_INPUT);
        assertThat(exitFor(422, "{}")).isEqualTo(ExitCodes.INVALID_INPUT);
        assertThat(exitFor(401, "{}")).isEqualTo(ExitCodes.AUTH);
        assertThat(exitFor(403, "{}")).isEqualTo(ExitCodes.AUTH);
        assertThat(exitFor(500, "{}")).isEqualTo(ExitCodes.UNAVAILABLE);
        assertThat(exitFor(503, "{}")).isEqualTo(ExitCodes.UNAVAILABLE);
    }

    @Test
    void emptyNoContentIsSuccessUnlessNextClaim() {
        nextStatus = 204;
        nextBody = null;
        ApiResult result = client(null, null).send("DELETE", "/plans/p/task/t-1/lease", null);

        assertThat(ExitCodes.of(result, false)).isEqualTo(ExitCodes.OK);
        assertThat(ExitCodes.of(result, true)).isEqualTo(ExitCodes.NOTHING_READY);
    }

    @Test
    void errorBodyIsPrintedOnStdout() throws IOException {
        String problem = "{\"type\":\"about:blank\",\"status\":409,\"code\":\"conflict\"}";
        ApiResult result = reply(409, problem);

        StringWriter out = new StringWriter();
        int exit = ResultPrinter.print(result, false, false, out);

        assertThat(exit).isEqualTo(ExitCodes.CONFLICT);
        assertThat(out.toString()).isEqualTo(problem);
    }

    @Test
    void prettyReindentsJsonOnly() throws IOException {
        ApiResult json = reply(200, "{\"a\":1,\"b\":[2]}");
        StringWriter pretty = new StringWriter();
        ResultPrinter.print(json, true, false, pretty);

        assertThat(pretty.toString()).contains("\n").contains("\"a\" : 1");

        ApiResult notJson = reply(200, "plain text");
        StringWriter unchanged = new StringWriter();
        ResultPrinter.print(notJson, true, false, unchanged);
        assertThat(unchanged.toString()).isEqualTo("plain text");
    }

    @Test
    void networkFailureIsExitSevenWithProblemJson() throws IOException {
        int closedPort;
        try (ServerSocket probe = new ServerSocket(0, 1, java.net.InetAddress.getByName("127.0.0.1"))) {
            closedPort = probe.getLocalPort();
        }
        ClientConfig config = new ClientConfig("http://127.0.0.1:" + closedPort, null, null, null, null);
        ApiResult result = ApiClient.create(config, Map.of()).send("GET", "/info", null);

        assertThat(result.status()).isEqualTo(ApiResult.NO_RESPONSE);
        assertThat(result.body()).contains("\"code\":\"unavailable\"").contains("\"status\":503");
        StringWriter out = new StringWriter();
        assertThat(ResultPrinter.print(result, false, false, out)).isEqualTo(ExitCodes.UNAVAILABLE);
        assertThat(out.toString()).startsWith("{").contains("unavailable");
    }

    @Test
    void timeoutDefaultsTo30SecondsAndParsesUnits() {
        assertThat(ApiClient.parseTimeout(null)).isEqualTo(Duration.ofSeconds(30));
        assertThat(ApiClient.parseTimeout(" ")).isEqualTo(Duration.ofSeconds(30));
        assertThat(ApiClient.parseTimeout("12")).isEqualTo(Duration.ofSeconds(12));
        assertThat(ApiClient.parseTimeout("12s")).isEqualTo(Duration.ofSeconds(12));
        assertThat(ApiClient.parseTimeout("500ms")).isEqualTo(Duration.ofMillis(500));
        assertThat(ApiClient.parseTimeout("2m")).isEqualTo(Duration.ofMinutes(2));
    }

    @Test
    void invalidTimeoutIsRejected() {
        assertThatThrownBy(() -> ApiClient.parseTimeout("soon")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ApiClient.parseTimeout("0")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ApiClient.parseTimeout("5h")).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void timeoutFromEnvironmentIsUsed() {
        ClientConfig config = new ClientConfig(baseUrl(), null, null, null, null);

        assertThat(ApiClient.create(config, Map.of(ApiClient.TIMEOUT_ENV, "7")).timeout())
                .isEqualTo(Duration.ofSeconds(7));
    }

    @Test
    void traceparentFromEnvIsSentAsAChildOfTheCaller() {
        nextStatus = 200;
        nextBody = "{}";
        ClientConfig config = new ClientConfig(baseUrl(), null, null, null, null);
        Map<String, String> env = Map.of("TRACEPARENT", "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01");

        ApiClient.create(config, env).send("GET", "/plans/p/task", null);

        String traceparent = seen.get(0).headers().get("traceparent");
        assertThat(traceparent).matches("00-4bf92f3577b34da6a3ce929d0e0e4736-[0-9a-f]{16}-01");
        assertThat(traceparent).isNotEqualTo("00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01");
    }

    @Test
    void noTraceparentWithoutEnvOrCollector() {
        nextStatus = 200;
        nextBody = "{}";

        client(null, null).send("GET", "/plans/p/task", null);

        assertThat(seen.get(0).headers()).doesNotContainKey("traceparent");
    }

    @Test
    void collectorGetsOneClientSpanOfTheTraceSentToTheServer() {
        nextStatus = 200;
        nextBody = "{}";
        ClientConfig config = new ClientConfig(baseUrl(), null, null, null, null);
        // The fake server is also the collector: its /v1/traces receives the exported span.
        Map<String, String> env = Map.of("OTEL_EXPORTER_OTLP_ENDPOINT", baseUrl());

        ApiClient.create(config, env).send("GET", "/plans/p/task?limit=1", null);

        Seen api = seen.stream()
                .filter(s -> s.path().startsWith("/api/"))
                .findFirst()
                .orElseThrow();
        Seen export = seen.stream()
                .filter(s -> s.path().equals("/v1/traces"))
                .findFirst()
                .orElseThrow();
        String traceId = api.headers().get("traceparent").substring(3, 35);
        assertThat(api.headers().get("traceparent")).matches("00-[0-9a-f]{32}-[0-9a-f]{16}-01");
        assertThat(export.body())
                .contains("\"traceId\":\"" + traceId + "\"")
                .contains("\"name\":\"HTTP GET\"")
                .contains("\"key\":\"url.path\"")
                .contains("\"stringValue\":\"/api/v1/plans/p/task\"")
                .doesNotContain("limit=1");
    }

    private int exitFor(int status, String body) {
        return ExitCodes.of(reply(status, body), false);
    }
}
