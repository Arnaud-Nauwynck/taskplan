package org.taskplan.cli.mcp;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.Writer;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.function.Consumer;
import org.taskplan.cli.config.ClientConfig;
import org.taskplan.client.Json;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * The stdio side of {@code taskplan mcp}: reads JSON-RPC messages, one per line, from the MCP client and forwards each one
 * unchanged to the server's Streamable HTTP endpoint {@code <url>/mcp} (PRD.md "MCP interface"). Replies come back on stdout,
 * one compact JSON message per line, whether the server answered with a JSON body or an SSE stream.
 *
 * <p>The bridge adds no logic of its own: it does not read or change the messages. It sends the configured bearer token and
 * agent, keeps the {@code Mcp-Session-Id} the server assigns, and relays the server's {@code GET /mcp} notification stream
 * (for example {@code notifications/tools/list_changed}) to stdout. Diagnostics go to stderr only; stdout carries only
 * JSON-RPC.
 *
 * <p>Messages are forwarded one at a time, in order. A request the server cannot answer (no connection, or an HTTP error
 * without a JSON-RPC body) gets a JSON-RPC error with the request's id, so the client does not wait forever.
 */
public final class McpBridge {

    /** The MCP endpoint path, relative to the server base URL. */
    public static final String MCP_PATH = "/mcp";

    /** Header the server uses for the MCP session id (Streamable HTTP). */
    static final String SESSION_HEADER = "Mcp-Session-Id";

    /** JSON-RPC error code for a request the server could not answer. */
    static final int SERVER_UNAVAILABLE = -32000;

    private static final String JSON = "application/json";
    private static final String SSE = "text/event-stream";
    private static final String ACCEPT = JSON + ", " + SSE;

    private final ClientConfig config;
    private final HttpClient http;
    private final Writer out;
    private final Writer err;
    private final Duration retryDelay;
    private final Object outLock = new Object();

    private volatile String sessionId;

    /**
     * @param config the server URL, token and agent to use
     * @param http the HTTP client (no request timeout: a tool call may take a while)
     * @param out the stdout writer, which receives JSON-RPC messages only
     * @param err the stderr writer, which receives diagnostics only
     * @param retryDelay the pause before the notification stream reconnects after it ends or breaks
     */
    public McpBridge(ClientConfig config, HttpClient http, Writer out, Writer err, Duration retryDelay) {
        this.config = config;
        this.http = http;
        this.out = out;
        this.err = err;
        this.retryDelay = retryDelay;
    }

    /** The endpoint the bridge forwards to: the server URL without trailing slashes, plus {@value #MCP_PATH}. */
    public static String endpoint(String serverUrl) {
        String base = serverUrl;
        while (base.endsWith("/")) {
            base = base.substring(0, base.length() - 1);
        }
        return base + MCP_PATH;
    }

    /**
     * Runs until {@code in} reaches end of stream. Starts the notification stream in a daemon thread first.
     *
     * @param in the MCP client's messages, one JSON-RPC message per line
     */
    public void run(BufferedReader in) throws IOException {
        Thread listener = new Thread(this::listenNotifications, "taskplan-mcp-notifications");
        listener.setDaemon(true);
        listener.start();
        try {
            String line;
            while ((line = in.readLine()) != null) {
                if (!line.isBlank()) {
                    forward(line);
                }
            }
        } finally {
            listener.interrupt();
        }
    }

    /** Forwards one message and writes the reply messages (if any) to stdout. */
    void forward(String message) {
        JsonNode id = idOf(message);
        HttpRequest.Builder request = request(HttpRequest.newBuilder(URI.create(endpoint(config.url())))
                        .header("Content-Type", JSON)
                        .header("Accept", ACCEPT))
                .POST(BodyPublishers.ofString(message, StandardCharsets.UTF_8));
        try {
            HttpResponse<InputStream> response = http.send(request.build(), HttpResponse.BodyHandlers.ofInputStream());
            response.headers().firstValue(SESSION_HEADER).ifPresent(value -> sessionId = value);
            int status = response.statusCode();
            try (InputStream body = response.body()) {
                if (status / 100 != 2) {
                    String text = new String(body.readAllBytes(), StandardCharsets.UTF_8);
                    reportHttpError(id, status, text);
                    return;
                }
                if (status == 202 || status == 204) {
                    return; // accepted: a notification or a response, no reply expected
                }
                String type = response.headers().firstValue("Content-Type").orElse("");
                if (type.contains(SSE)) {
                    readSse(body, this::emitText);
                } else {
                    emitText(new String(body.readAllBytes(), StandardCharsets.UTF_8));
                }
            }
        } catch (IOException e) {
            reportUnavailable(id, e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * The notification stream: relays server messages to stdout until the bridge stops. A stream that ends or breaks is
     * opened again after {@link #retryDelay}; a refusal by the server (for example 401) ends the relay.
     */
    void listenNotifications() {
        while (!Thread.currentThread().isInterrupted()) {
            try {
                HttpRequest request = request(HttpRequest.newBuilder(URI.create(endpoint(config.url())))
                                .header("Accept", SSE))
                        .GET()
                        .build();
                HttpResponse<InputStream> response = http.send(request, HttpResponse.BodyHandlers.ofInputStream());
                if (response.statusCode() / 100 != 2) {
                    try (InputStream body = response.body()) {
                        String text = new String(body.readAllBytes(), StandardCharsets.UTF_8);
                        log("notification stream not available: HTTP " + response.statusCode() + " " + text);
                    }
                    return; // the server refuses the stream: a retry would not help
                }
                try (InputStream body = response.body()) {
                    readSse(body, this::emitText);
                }
                log("notification stream closed by the server; reconnecting");
            } catch (IOException e) {
                log("notification stream failed: " + e.getMessage());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
            try {
                Thread.sleep(retryDelay.toMillis());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    private HttpRequest.Builder request(HttpRequest.Builder builder) {
        builder.header("User-Agent", "taskplan-mcp");
        if (config.token() != null) {
            builder.header("Authorization", "Bearer " + config.token());
        }
        if (config.agent() != null) {
            builder.header("Taskplan-Agent", config.agent());
        }
        String session = sessionId;
        if (session != null) {
            builder.header(SESSION_HEADER, session);
        }
        return builder;
    }

    /** Relays the {@code data} of each SSE event; comments and other fields are dropped. */
    static void readSse(InputStream in, Consumer<String> onEvent) throws IOException {
        BufferedReader reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8));
        StringBuilder data = null;
        String line;
        while ((line = reader.readLine()) != null) {
            if (line.isEmpty()) {
                if (data != null) {
                    onEvent.accept(data.toString());
                    data = null;
                }
            } else if (line.startsWith("data:")) {
                String value = line.substring("data:".length());
                if (value.startsWith(" ")) {
                    value = value.substring(1);
                }
                if (data == null) {
                    data = new StringBuilder(value);
                } else {
                    data.append('\n').append(value);
                }
            }
        }
        if (data != null) {
            onEvent.accept(data.toString());
        }
    }

    /** Writes one message as a compact JSON line on stdout; text that is not JSON goes to stderr instead. */
    private void emitText(String text) {
        if (text.isBlank()) {
            return;
        }
        JsonNode node;
        try {
            node = Json.mapper().readTree(text);
        } catch (JacksonException e) {
            log("dropped a non-JSON message from the server: " + text);
            return;
        }
        if (node == null || !node.isObject()) {
            log("dropped a non-object message from the server: " + text);
            return;
        }
        String compact = Json.mapper().writeValueAsString(node);
        synchronized (outLock) {
            try {
                out.write(compact);
                out.write('\n');
                out.flush();
            } catch (IOException e) {
                log("cannot write to stdout: " + e.getMessage());
            }
        }
    }

    private void reportHttpError(JsonNode id, int status, String body) {
        if (id == null) {
            log("server answered HTTP " + status + " to a notification: " + body);
            return;
        }
        // The server's own JSON-RPC error body, when it sent one, is forwarded as it is.
        JsonNode parsed = parseOrNull(body);
        if (parsed != null && parsed.isObject() && parsed.has("jsonrpc")) {
            emitText(body);
            return;
        }
        emitError(id, SERVER_UNAVAILABLE, "server answered HTTP " + status + ": " + body.strip());
    }

    private void reportUnavailable(JsonNode id, String detail) {
        log("cannot reach the server at " + endpoint(config.url()) + ": " + detail);
        if (id != null) {
            emitError(id, SERVER_UNAVAILABLE, "cannot reach the server at " + endpoint(config.url()) + ": " + detail);
        }
    }

    private void emitError(JsonNode id, int code, String message) {
        ObjectNode error = Json.mapper().createObjectNode();
        error.put("jsonrpc", "2.0");
        error.set("id", id);
        ObjectNode detail = error.putObject("error");
        detail.put("code", code);
        detail.put("message", message);
        emitText(Json.mapper().writeValueAsString(error));
    }

    /** The request id of a message, or null for a notification, a response or text that is not a JSON-RPC request. */
    private static JsonNode idOf(String message) {
        JsonNode node = parseOrNull(message);
        if (node == null || !node.isObject() || !node.has("method")) {
            return null;
        }
        JsonNode id = node.get("id");
        return id == null || id.isNull() ? null : id;
    }

    private static JsonNode parseOrNull(String text) {
        try {
            return Json.mapper().readTree(text);
        } catch (JacksonException e) {
            return null;
        }
    }

    private void log(String message) {
        synchronized (err) {
            try {
                err.write("taskplan mcp: " + message + "\n");
                err.flush();
            } catch (IOException ignored) {
                // Diagnostics are best effort.
            }
        }
    }
}
