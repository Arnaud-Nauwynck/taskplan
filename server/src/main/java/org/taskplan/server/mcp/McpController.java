package org.taskplan.server.mcp;

import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse;
import java.net.http.HttpResponse.BodyHandlers;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.info.BuildProperties;
import org.springframework.context.event.ContextClosedEvent;
import org.springframework.context.event.EventListener;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import org.taskplan.server.core.TypeCatalog;
import org.taskplan.server.mcp.McpShortcuts.Reply;
import org.taskplan.server.openapi.OpenApiDocuments;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * The MCP endpoint at {@code /mcp} (Streamable HTTP transport, PRD.md "MCP interface"). The server is built into the API
 * process, and its tools are the REST operations of the OpenAPI document ({@link McpTools}).
 *
 * <p>{@code POST /mcp} takes one JSON-RPC message and answers requests with a JSON body; notifications and responses get
 * {@code 202}. {@code GET /mcp} with {@code Accept: text/event-stream} opens a stream on which the server sends
 * {@code notifications/tools/list_changed} when a type is registered or removed.
 *
 * <p>A tool call is a loopback HTTP call to the REST API with the caller's {@code Authorization} header, so authentication
 * and RBAC are the REST ones: no second permission path can drift from them.
 */
@RestController
@RequestMapping("/mcp")
public class McpController {

    /** The protocol version this server speaks; older ones it accepts are listed in {@link #SUPPORTED_VERSIONS}. */
    static final String PROTOCOL_VERSION = "2025-06-18";

    static final List<String> SUPPORTED_VERSIONS = List.of(PROTOCOL_VERSION, "2025-03-26");

    private static final JsonMapper JSON = JsonMapper.shared();
    private static final String API = "/api/v1";
    private static final String JSONRPC = "2.0";

    private static final int PARSE_ERROR = -32700;
    private static final int INVALID_REQUEST = -32600;
    private static final int METHOD_NOT_FOUND = -32601;
    private static final int INVALID_PARAMS = -32602;

    private final OpenApiDocuments documents;
    private final ObjectProvider<BuildProperties> build;
    private final HttpClient loopback = HttpClient.newHttpClient();
    private final List<SseEmitter> streams = new CopyOnWriteArrayList<>();
    private final McpShortcuts shortcuts;
    private volatile boolean closing;

    // The tools of the last document; the document string changes only with the registered types.
    private String toolsDocument;
    private List<McpTools.Tool> tools = List.of();

    public McpController(
            OpenApiDocuments documents,
            TypeCatalog catalog,
            ObjectProvider<BuildProperties> build,
            @Value("${taskplan.mcp.default-plan:root}") String defaultPlan) {
        this.documents = documents;
        this.build = build;
        this.shortcuts = new McpShortcuts(defaultPlan);
        catalog.addListener(change -> notifyToolsChanged());
    }

    /** One JSON-RPC message from the client. */
    @PostMapping
    public ResponseEntity<String> post(
            @RequestBody String body,
            @RequestParam(name = "toolset", required = false) String toolset,
            HttpServletRequest request) {
        JsonNode message;
        try {
            message = JSON.readTree(body);
        } catch (JacksonException e) {
            return reply(error(JSON.nullNode(), PARSE_ERROR, "parse error: " + e.getOriginalMessage()));
        }
        if (message == null || !message.isObject()) {
            return reply(error(JSON.nullNode(), INVALID_REQUEST, "expected one JSON-RPC message object"));
        }
        JsonNode id = message.get("id");
        JsonNode method = message.get("method");
        if (method == null || !method.isString()) {
            return ResponseEntity.accepted().build(); // a response to a request of the server: nothing to do
        }
        if (id == null) {
            return ResponseEntity.accepted().build(); // a notification such as notifications/initialized
        }
        ObjectNode response;
        try {
            response = dispatch(id, method.stringValue(), message.path("params"), toolset, request);
        } catch (IllegalArgumentException e) {
            response = error(id, INVALID_PARAMS, e.getMessage());
        }
        return reply(response);
    }

    /** The server-to-client stream: tool list changes. */
    @GetMapping(produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter stream() {
        SseEmitter emitter = new SseEmitter(0L); // no timeout: the client closes it
        try {
            // An SSE response is committed with its first event: an open comment lets the client see the stream at
            // once.
            emitter.send(SseEmitter.event().comment("stream open"));
        } catch (IOException e) {
            throw new IllegalStateException("cannot open the MCP stream", e);
        }
        streams.add(emitter);
        emitter.onCompletion(() -> streams.remove(emitter));
        emitter.onTimeout(() -> streams.remove(emitter));
        emitter.onError(e -> streams.remove(emitter));
        if (closing) {
            emitter.complete(); // opened during shutdown: onShutdown may have missed it
        }
        return emitter;
    }

    /** Ends every stream before the web server drains requests, which would otherwise wait for them. */
    @EventListener(ContextClosedEvent.class)
    public void onShutdown() {
        closing = true;
        streams.forEach(SseEmitter::complete);
    }

    private ObjectNode dispatch(JsonNode id, String method, JsonNode params, String toolset, HttpServletRequest request)
            throws IllegalArgumentException {
        return switch (method) {
            case "initialize" -> result(id, initialize(params));
            case "ping" -> result(id, JSON.createObjectNode());
            case "tools/list" -> result(id, listTools(McpTools.Toolset.parse(toolset)));
            case "tools/call" -> callTool(id, params, McpTools.Toolset.parse(toolset), request);
            default -> error(id, METHOD_NOT_FOUND, "method not found: " + method);
        };
    }

    private ObjectNode initialize(JsonNode params) {
        String requested = params.path("protocolVersion").stringValue();
        String version = SUPPORTED_VERSIONS.contains(requested) ? requested : PROTOCOL_VERSION;
        ObjectNode result = JSON.createObjectNode();
        result.put("protocolVersion", version);
        result.putObject("capabilities").putObject("tools").put("listChanged", true);
        ObjectNode info = result.putObject("serverInfo");
        info.put("name", "taskplan");
        info.put(
                "version",
                build.getIfAvailable() == null ? "dev" : build.getIfAvailable().getVersion());
        result.put(
                "instructions",
                "taskplan: a task DAG tracker. Tools are the REST operations of the API (createTask, getTask, listTasks,"
                        + " patchTask, ...). Use plan to address a plan, e.g. root.");
        return result;
    }

    private ObjectNode listTools(McpTools.Toolset toolset) {
        ArrayNode array = JSON.createArrayNode();
        for (McpTools.Tool tool : currentTools()) {
            if (toolset.includes(tool)) {
                ObjectNode entry = array.addObject();
                entry.put("name", tool.name());
                entry.put("description", tool.description());
                entry.set("inputSchema", tool.inputSchema());
            }
        }
        for (McpShortcuts.Shortcut shortcut : shortcuts.all()) {
            ObjectNode entry = array.addObject();
            entry.put("name", shortcut.name());
            entry.put("description", shortcut.description());
            entry.set("inputSchema", shortcut.inputSchema());
        }
        ObjectNode result = JSON.createObjectNode();
        result.set("tools", array);
        return result;
    }

    private ObjectNode callTool(JsonNode id, JsonNode params, McpTools.Toolset toolset, HttpServletRequest request) {
        String name = params.path("name").stringValue();
        JsonNode arguments = params.path("arguments");
        ObjectNode args = arguments.isObject() ? (ObjectNode) arguments.deepCopy() : JSON.createObjectNode();
        McpShortcuts.Shortcut shortcut = shortcuts.find(name).orElse(null);
        McpTools.Tool tool = shortcut != null
                ? null
                : currentTools().stream()
                        .filter(t -> t.name().equals(name) && toolset.includes(t))
                        .findFirst()
                        .orElse(null);
        if (shortcut == null && tool == null) {
            return error(id, INVALID_PARAMS, "unknown tool: " + name);
        }
        try {
            if (shortcut != null) {
                return result(id, invokeShortcut(shortcut, args, request));
            }
            return result(id, invoke(tool, args, request));
        } catch (IOException e) {
            return result(id, toolError(0, "cannot reach the API: " + e.getMessage()));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return result(id, toolError(0, "interrupted"));
        }
    }

    /** Runs a shortcut: its REST calls go over loopback, so each step is checked as the REST call it makes. */
    private ObjectNode invokeShortcut(McpShortcuts.Shortcut shortcut, ObjectNode args, HttpServletRequest request)
            throws IOException, InterruptedException {
        for (JsonNode required : shortcut.inputSchema().path("required")) {
            if (!args.has(required.stringValue())) {
                return toolError(400, "missing argument: " + required.stringValue());
            }
        }
        try {
            return toolResult(shortcut.handler()
                    .run(
                            (method, path, query, contentType, body, headers) ->
                                    send(request, method, path, query, contentType, body, headers),
                            args));
        } catch (IllegalArgumentException e) {
            return toolError(400, e.getMessage());
        }
    }

    /** Calls the REST operation of {@code tool} over loopback and turns the response into a tool result. */
    private ObjectNode invoke(McpTools.Tool tool, ObjectNode args, HttpServletRequest request)
            throws IOException, InterruptedException {
        for (JsonNode required : tool.inputSchema().path("required")) {
            if (!args.has(required.stringValue())) {
                return toolError(0, "missing argument: " + required.stringValue());
            }
        }
        String path = tool.pathTemplate();
        for (String param : tool.pathParams()) {
            path = path.replace("{" + param + "}", encode(args.path(param).asString()));
        }
        Map<String, String> query = new LinkedHashMap<>();
        for (String param : tool.queryParams()) {
            if (args.has(param)) {
                query.put(param, args.get(param).asString());
            }
        }
        Map<String, String> headers = new LinkedHashMap<>();
        for (String header : tool.headerParams()) {
            if (args.has(header)) {
                headers.put(header, args.get(header).asString());
            }
        }
        String method = tool.method().toUpperCase(Locale.ROOT);
        String body = null;
        if (tool.bodyMediaType() != null) {
            ObjectNode bodyObject = JSON.createObjectNode();
            Set<String> nonBody = tool.nonBodyArguments();
            for (Map.Entry<String, JsonNode> arg : args.properties()) {
                if (!nonBody.contains(arg.getKey())) {
                    bodyObject.set(arg.getKey(), arg.getValue());
                }
            }
            body = JSON.writeValueAsString(bodyObject);
        }
        return toolResult(send(request, method, path, query, tool.bodyMediaType(), body, headers));
    }

    /**
     * One REST call over loopback, with the caller's {@code Authorization} header. {@code path} is below {@code /api/v1}; a
     * null query value is left out.
     */
    private Reply send(
            HttpServletRequest request,
            String method,
            String path,
            Map<String, String> query,
            String contentType,
            String body,
            Map<String, String> headers)
            throws IOException, InterruptedException {
        StringBuilder url = new StringBuilder(origin(request)).append(API).append(path);
        char separator = '?';
        for (Map.Entry<String, String> param :
                query == null ? Map.<String, String>of().entrySet() : query.entrySet()) {
            if (param.getValue() != null) {
                url.append(separator).append(encode(param.getKey())).append('=').append(encode(param.getValue()));
                separator = '&';
            }
        }
        HttpRequest.Builder http =
                HttpRequest.newBuilder(URI.create(url.toString())).header("Accept", MediaType.APPLICATION_JSON_VALUE);
        String authorization = request.getHeader(HttpHeaders.AUTHORIZATION);
        if (authorization != null) {
            http.header(HttpHeaders.AUTHORIZATION, authorization);
        }
        headers.forEach(http::header);
        if (contentType != null) {
            http.header(HttpHeaders.CONTENT_TYPE, contentType);
        }
        http.method(method, body == null ? BodyPublishers.noBody() : BodyPublishers.ofString(body));
        HttpResponse<String> response = loopback.send(http.build(), BodyHandlers.ofString(StandardCharsets.UTF_8));
        return new Reply(response.statusCode(), response.body(), parseOrText(response.body()));
    }

    /** A REST answer as a tool result: its body on success, its status and problem document otherwise. */
    private static ObjectNode toolResult(Reply reply) {
        if (!reply.ok()) {
            return toolError(reply.status(), reply.text(), reply.body());
        }
        ObjectNode result = JSON.createObjectNode();
        ObjectNode textual = result.putArray("content").addObject();
        textual.put("type", "text");
        textual.put("text", reply.text());
        if (reply.body().isObject()) {
            result.set("structuredContent", reply.body());
        }
        result.put("isError", false);
        return result;
    }

    private static ObjectNode toolError(int status, String text) {
        return toolError(status, text, JSON.getNodeFactory().stringNode(text));
    }

    private static ObjectNode toolError(int status, String text, JsonNode problem) {
        ObjectNode result = JSON.createObjectNode();
        ObjectNode content = result.putArray("content").addObject();
        content.put("type", "text");
        content.put("text", text);
        ObjectNode structured = result.putObject("structuredContent");
        structured.put("httpStatus", status);
        structured.set("problem", problem);
        result.put("isError", true);
        return result;
    }

    private JsonNode parseOrText(String body) {
        if (body == null || body.isBlank()) {
            return JSON.nullNode();
        }
        try {
            return JSON.readTree(body);
        } catch (JacksonException e) {
            return JSON.getNodeFactory().stringNode(body);
        }
    }

    /** The tools of the current document, rebuilt when the document changed. */
    private synchronized List<McpTools.Tool> currentTools() {
        String json = documents.json();
        if (json != toolsDocument) {
            tools = McpTools.from((ObjectNode) JSON.readTree(json));
            toolsDocument = json;
        }
        return tools;
    }

    /** Sends {@code notifications/tools/list_changed} on every open stream, off the thread that changed the types. */
    private void notifyToolsChanged() {
        if (streams.isEmpty()) {
            return;
        }
        String message = "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/tools/list_changed\"}";
        Thread.startVirtualThread(() -> {
            for (SseEmitter stream : streams) {
                try {
                    stream.send(SseEmitter.event().data(message));
                } catch (IOException | IllegalStateException e) {
                    streams.remove(stream);
                }
            }
        });
    }

    /** The address this request arrived on, so the loopback call reaches the same listener whatever the bind address. */
    private static String origin(HttpServletRequest request) {
        String host = request.getLocalAddr();
        if (host.contains(":")) {
            host = "[" + host + "]";
        }
        return "http://" + host + ":" + request.getLocalPort();
    }

    private static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20");
    }

    private static ObjectNode result(JsonNode id, ObjectNode result) {
        ObjectNode response = JSON.createObjectNode().put("jsonrpc", JSONRPC);
        response.set("id", id);
        response.set("result", result);
        return response;
    }

    private static ObjectNode error(JsonNode id, int code, String message) {
        ObjectNode response = JSON.createObjectNode().put("jsonrpc", JSONRPC);
        response.set("id", id);
        response.putObject("error").put("code", code).put("message", message);
        return response;
    }

    private static ResponseEntity<String> reply(ObjectNode response) {
        return ResponseEntity.ok().contentType(MediaType.APPLICATION_JSON).body(JSON.writeValueAsString(response));
    }
}
