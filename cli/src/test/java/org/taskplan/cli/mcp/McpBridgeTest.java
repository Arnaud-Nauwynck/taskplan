package org.taskplan.cli.mcp;

import static org.assertj.core.api.Assertions.assertThat;

import com.sun.net.httpserver.HttpServer;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.Reader;
import java.io.StringWriter;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.taskplan.cli.config.ClientConfig;
import org.taskplan.client.Json;
import tools.jackson.databind.JsonNode;

/** {@code taskplan mcp}: forwards JSON-RPC lines to the server's /mcp and relays the replies to stdout. */
class McpBridgeTest {

    private static final String LIST = "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/list\"}";
    private static final String TOOLS_REPLY =
            "{\n  \"jsonrpc\": \"2.0\",\n  \"id\": 1,\n" + "  \"result\": {\"tools\": [{\"name\": \"getTask\"}]}\n}";

    private HttpServer server;
    private final List<String> bodies = new CopyOnWriteArrayList<>();
    private final List<String> authorizations = new CopyOnWriteArrayList<>();
    private final List<String> agents = new CopyOnWriteArrayList<>();
    private final List<String> sessions = new CopyOnWriteArrayList<>();
    private final StringWriter out = new StringWriter();
    private final StringWriter err = new StringWriter();
    private final AtomicReference<String> postReply = new AtomicReference<>(TOOLS_REPLY);
    private final AtomicReference<String> postContentType = new AtomicReference<>("application/json");
    private final AtomicReference<Integer> postStatus = new AtomicReference<>(200);

    @BeforeEach
    void startServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/mcp", exchange -> {
            if ("GET".equals(exchange.getRequestMethod())) {
                handleStream(exchange);
                return;
            }
            bodies.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            authorizations.add(String.valueOf(exchange.getRequestHeaders().getFirst("Authorization")));
            agents.add(String.valueOf(exchange.getRequestHeaders().getFirst("Taskplan-Agent")));
            sessions.add(String.valueOf(exchange.getRequestHeaders().getFirst("Mcp-Session-Id")));
            exchange.getResponseHeaders().add("Mcp-Session-Id", "session-1");
            exchange.getResponseHeaders().add("Content-Type", postContentType.get());
            if (bodies.get(bodies.size() - 1).contains("\"notifications/")) {
                exchange.sendResponseHeaders(202, -1);
            } else {
                byte[] bytes = postReply.get().getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(postStatus.get(), bytes.length);
                exchange.getResponseBody().write(bytes);
            }
            exchange.close();
        });
        server.start();
    }

    /**
     * The notification stream is refused (405) unless a test clears this flag: then the first stream answers with one
     * list_changed notification and ends, and later ones are refused.
     */
    private final AtomicBoolean streamOpened = new AtomicBoolean(true);

    private void handleStream(com.sun.net.httpserver.HttpExchange exchange) throws IOException {
        if (streamOpened.getAndSet(true)) {
            exchange.sendResponseHeaders(405, -1);
            exchange.close();
            return;
        }
        byte[] bytes =
                ("event: message\ndata: {\"jsonrpc\":\"2.0\",\"method\":\"notifications/tools/list_changed\"}\n\n")
                        .getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
        exchange.sendResponseHeaders(200, 0);
        exchange.getResponseBody().write(bytes);
        exchange.close();
    }

    @AfterEach
    void stopServer() {
        server.stop(0);
    }

    private String url() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    private McpBridge bridge(String serverUrl, String token, String agent) {
        ClientConfig config = new ClientConfig(serverUrl, token, agent, null, null);
        return new McpBridge(config, HttpClient.newHttpClient(), out, err, Duration.ofMillis(10));
    }

    private static BufferedReader lines(String... lines) {
        return new BufferedReader(new java.io.StringReader(String.join("\n", lines) + "\n"));
    }

    private List<String> stdoutLines() {
        return out.toString().lines().toList();
    }

    @Test
    void forwardsRequestAndRelaysReplyAsOneLine() throws IOException {
        bridge(url(), "secret", "agent-a").run(lines(LIST));

        assertThat(bodies).containsExactly(LIST);
        assertThat(authorizations).containsExactly("Bearer secret");
        assertThat(agents).containsExactly("agent-a");
        // the pretty-printed server reply comes out as a single compact line
        assertThat(stdoutLines()).hasSize(1);
        JsonNode reply = Json.mapper().readTree(stdoutLines().get(0));
        assertThat(reply.get("result").get("tools").get(0).get("name").asString())
                .isEqualTo("getTask");
    }

    @Test
    void sendsNoAuthorizationWithoutToken() throws IOException {
        bridge(url(), null, null).run(lines(LIST));

        assertThat(authorizations).containsExactly("null");
        assertThat(agents).containsExactly("null");
    }

    @Test
    void keepsTheSessionIdTheServerAssigns() throws IOException {
        bridge(url(), null, null).run(lines(LIST, LIST));

        assertThat(sessions).containsExactly("null", "session-1");
    }

    @Test
    void notificationsGetNoReply() throws IOException {
        String notification = "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/initialized\"}";

        bridge(url(), null, null).run(lines(notification));

        assertThat(bodies).containsExactly(notification);
        assertThat(out.toString()).isEmpty();
    }

    @Test
    void relaysSseRepliesEvenWhenSplitIntoEvents() throws IOException {
        postContentType.set("text/event-stream");
        postReply.set(": keep-alive\n\nevent: message\ndata: {\"jsonrpc\":\"2.0\",\"id\":1,\"result\":{}}\n\n");

        bridge(url(), null, null).run(lines(LIST));

        assertThat(stdoutLines()).containsExactly("{\"jsonrpc\":\"2.0\",\"id\":1,\"result\":{}}");
    }

    @Test
    void relaysServerJsonRpcErrorBodyOfHttpErrorAsItIs() throws IOException {
        postStatus.set(400);
        postReply.set("{\"jsonrpc\":\"2.0\",\"id\":1,\"error\":{\"code\":-32602,\"message\":\"bad\"}}");

        bridge(url(), null, null).run(lines(LIST));

        assertThat(stdoutLines())
                .containsExactly("{\"jsonrpc\":\"2.0\",\"id\":1,\"error\":{\"code\":-32602,\"message\":\"bad\"}}");
    }

    @Test
    void httpErrorWithoutJsonRpcBodyBecomesAnErrorReplyWithTheRequestId() throws IOException {
        postStatus.set(401);
        postReply.set("unauthorized");

        bridge(url(), null, null).run(lines("{\"jsonrpc\":\"2.0\",\"id\":7,\"method\":\"tools/call\"}"));

        JsonNode reply = Json.mapper().readTree(stdoutLines().get(0));
        assertThat(reply.get("id").asInt()).isEqualTo(7);
        assertThat(reply.get("error").get("code").asInt()).isEqualTo(McpBridge.SERVER_UNAVAILABLE);
        assertThat(reply.get("error").get("message").asString()).contains("HTTP 401");
    }

    @Test
    void unreachableServerGivesAnErrorReplyForARequestAndADiagnosticOnStderr() throws IOException {
        String deadUrl;
        try (ServerSocket socket = new ServerSocket(0, 1, java.net.InetAddress.getLoopbackAddress())) {
            deadUrl = "http://127.0.0.1:" + socket.getLocalPort();
        }

        bridge(deadUrl, null, null).run(lines("{\"jsonrpc\":\"2.0\",\"id\":3,\"method\":\"ping\"}"));

        JsonNode reply = Json.mapper().readTree(stdoutLines().get(0));
        assertThat(reply.get("id").asInt()).isEqualTo(3);
        assertThat(reply.get("error").get("code").asInt()).isEqualTo(McpBridge.SERVER_UNAVAILABLE);
        assertThat(err.toString()).contains("cannot reach the server");
    }

    @Test
    void relaysNotificationStreamToStdout() throws IOException {
        streamOpened.set(false);
        Reader untilRelayed = new Reader() {
            @Override
            public int read(char[] buffer, int off, int len) throws IOException {
                long deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
                while (!out.toString().contains("list_changed") && System.nanoTime() < deadline) {
                    try {
                        Thread.sleep(10);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                }
                return -1;
            }

            @Override
            public void close() {}
        };

        bridge(url(), null, null).run(new BufferedReader(untilRelayed));

        assertThat(stdoutLines())
                .containsExactly("{\"jsonrpc\":\"2.0\",\"method\":\"notifications/tools/list_changed\"}");
    }

    @Test
    void endpointIsTheServerUrlPlusMcpPath() {
        assertThat(McpBridge.endpoint("http://localhost:8080")).isEqualTo("http://localhost:8080/mcp");
        assertThat(McpBridge.endpoint("http://localhost:8080//")).isEqualTo("http://localhost:8080/mcp");
    }
}
