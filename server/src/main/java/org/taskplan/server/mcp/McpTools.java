package org.taskplan.server.mcp;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.taskplan.server.openapi.OpenApiGenerator;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * The MCP tools of the server: one per REST operation of the OpenAPI document (PRD-technical.md, "OpenAPI and MCP"). The
 * tools are read from the same document that {@code /api/v1/openapi.json} serves, so REST and MCP never drift.
 *
 * <p>A tool is named after its {@code operationId}. Its input is one object: the path and query parameters, the header
 * parameters and the members of the request body, merged. Its result is the JSON body of the response. Watch operations
 * (NDJSON or SSE responses) are not tools.
 *
 * <p>Two toolsets (PRD.md, "MCP interface"): {@link Toolset#AGENT} (the default) leaves out replace operations and the
 * security types ({@link #SECURITY_TYPES}); {@link Toolset#ALL} is every operation. Both are still subject to RBAC on the REST
 * side, so the toolset changes the list, not the permissions.
 */
final class McpTools {

    /** Types whose writes need {@code manage-security}: admin tools, left out of the agent toolset. */
    static final Set<String> SECURITY_TYPES =
            Set.of("role", "role-binding", "service-account", "api-key", "admission-hook");

    private static final JsonMapper JSON = JsonMapper.shared();
    private static final Set<String> METHODS = Set.of("get", "put", "post", "delete", "patch");
    private static final Set<String> STREAM_MEDIA_TYPES = Set.of("application/x-ndjson", "text/event-stream");
    private static final Set<String> NOT_BODY_TYPES = Set.of("server", "plan");
    private static final String JSON_MEDIA_TYPE = "application/json";

    /** The query parameter that turns a list into a stream: MCP returns one JSON result, so it is not an argument. */
    private static final String WATCH_PARAMETER = "watch";

    private McpTools() {}

    /** Which operations are listed and callable. */
    enum Toolset {
        AGENT,
        ALL;

        /** Parses the {@code toolset} query parameter; an absent value is {@link #AGENT}. */
        static Toolset parse(String value) {
            if (value == null || value.isBlank()) {
                return AGENT;
            }
            return switch (value.strip().toLowerCase(Locale.ROOT)) {
                case "agent" -> AGENT;
                case "all" -> ALL;
                default -> throw new IllegalArgumentException("unknown toolset '" + value + "': use agent or all");
            };
        }

        boolean includes(Tool tool) {
            return this == ALL || !tool.admin();
        }
    }

    /**
     * One tool.
     *
     * @param name the operation id
     * @param description the operation summary and description
     * @param method HTTP method, lower case
     * @param pathTemplate the path below {@code /api/v1}, e.g. {@code /plans/{plan}/task/{id}}
     * @param pathParams names of the path parameters
     * @param queryParams names of the query parameters
     * @param headerParams names of the header parameters, as in the document (e.g. {@code If-Match})
     * @param bodyMediaType media type of the request body, or null when the operation has none
     * @param admin whether this is an admin tool (replace, or a security type)
     * @param inputSchema the JSON schema of the arguments
     */
    record Tool(
            String name,
            String description,
            String method,
            String pathTemplate,
            List<String> pathParams,
            List<String> queryParams,
            List<String> headerParams,
            String bodyMediaType,
            boolean admin,
            ObjectNode inputSchema) {

        /** The names of the arguments that are not body members. */
        Set<String> nonBodyArguments() {
            Set<String> names = new java.util.HashSet<>(pathParams);
            names.addAll(queryParams);
            names.addAll(headerParams);
            return names;
        }
    }

    /** The tools of an OpenAPI document, in the order of its paths. */
    static List<Tool> from(ObjectNode document) {
        List<Tool> tools = new ArrayList<>();
        JsonNode paths = document.path("paths");
        for (Map.Entry<String, JsonNode> path : paths.properties()) {
            if (!(path.getValue() instanceof ObjectNode item)) {
                continue;
            }
            for (String method : METHODS) {
                if (item.get(method) instanceof ObjectNode operation && !streams(operation)) {
                    tools.add(tool(document, path.getKey(), method, item, operation));
                }
            }
        }
        return List.copyOf(tools);
    }

    private static Tool tool(ObjectNode document, String path, String method, ObjectNode item, ObjectNode operation) {
        String name = operation.path("operationId").stringValue();
        String tag = operation.path("tags").path(0).stringValue();
        ObjectNode schema = JSON.createObjectNode().put("type", "object");
        ObjectNode properties = schema.putObject("properties");
        ArrayNode required = schema.putArray("required");

        List<String> pathParams = new ArrayList<>();
        List<String> queryParams = new ArrayList<>();
        List<String> headerParams = new ArrayList<>();
        List<JsonNode> parameters = new ArrayList<>();
        item.path("parameters").forEach(parameters::add);
        operation.path("parameters").forEach(parameters::add);
        for (JsonNode raw : parameters) {
            JsonNode parameter = resolve(document, raw);
            String in = parameter.path("in").stringValue();
            String paramName = parameter.path("name").stringValue();
            if (in.equals("query") && paramName.equals(WATCH_PARAMETER)) {
                continue;
            }
            boolean isRequired = in.equals("path") || parameter.path("required").asBoolean(false);
            switch (in) {
                case "path" -> pathParams.add(paramName);
                case "query" -> queryParams.add(paramName);
                case "header" -> headerParams.add(paramName);
                default -> {
                    continue;
                }
            }
            JsonNode schemaNode = resolve(document, parameter.path("schema"));
            ObjectNode property = schemaNode.isObject()
                    ? ((ObjectNode) schemaNode).deepCopy()
                    : JSON.createObjectNode().put("type", "string");
            if (!parameter.path("description").isMissingNode()) {
                property.set("description", parameter.get("description"));
            }
            properties.set(paramName, property);
            if (isRequired) {
                required.add(paramName);
            }
        }

        String bodyMediaType = null;
        JsonNode requestBody = operation.get("requestBody");
        if (requestBody != null) {
            requestBody = resolve(document, requestBody);
            Iterator<Map.Entry<String, JsonNode>> content =
                    requestBody.path("content").properties().iterator();
            if (content.hasNext()) {
                Map.Entry<String, JsonNode> first = content.next();
                bodyMediaType = first.getKey();
                JsonNode bodySchema = resolve(document, first.getValue().path("schema"));
                if (bodySchema.path("properties").isEmpty() && !NOT_BODY_TYPES.contains(tag)) {
                    // A merge patch is any object; its fields are those of the type's body schema.
                    JsonNode typeBody = document.at("/components/schemas/" + OpenApiGenerator.pascal(tag) + "_Body");
                    if (!typeBody.isMissingNode()) {
                        bodySchema = typeBody;
                    }
                }
                Set<String> taken = new java.util.HashSet<>(pathParams);
                taken.addAll(queryParams);
                taken.addAll(headerParams);
                for (Map.Entry<String, JsonNode> property :
                        bodySchema.path("properties").properties()) {
                    if (!taken.contains(property.getKey())) {
                        properties.set(property.getKey(), property.getValue().deepCopy());
                    }
                }
                for (JsonNode field : bodySchema.path("required")) {
                    if (!taken.contains(field.stringValue()) && !contains(required, field.stringValue())) {
                        required.add(field.stringValue());
                    }
                }
            }
        }
        if (required.isEmpty()) {
            schema.remove("required");
        }

        String description = operation.path("summary").stringValue();
        if (operation.has("description")) {
            description = description + "\n\n" + operation.get("description").stringValue();
        }
        boolean admin = SECURITY_TYPES.contains(tag) || method.equals("put");
        return new Tool(
                name, description, method, path, pathParams, queryParams, headerParams, bodyMediaType, admin, schema);
    }

    /**
     * Whether the operation only answers with a stream: such watch operations are not tools. A list operation that also
     * streams when {@code watch} is set still is a tool; its watch parameter is left out (see {@link #WATCH_PARAMETER}).
     */
    private static boolean streams(ObjectNode operation) {
        boolean stream = false;
        for (Map.Entry<String, JsonNode> response : operation.path("responses").properties()) {
            JsonNode content = response.getValue().path("content");
            if (content.has(JSON_MEDIA_TYPE)) {
                return false;
            }
            for (String mediaType : STREAM_MEDIA_TYPES) {
                stream |= content.has(mediaType);
            }
        }
        return stream;
    }

    /** Follows a local {@code $ref} into the document; any other node is returned as it is. */
    private static JsonNode resolve(ObjectNode document, JsonNode node) {
        JsonNode current = node;
        for (int depth = 0; depth < 8 && current.has("$ref"); depth++) {
            String ref = current.get("$ref").stringValue();
            if (!ref.startsWith("#/")) {
                break;
            }
            current = document.at(ref.substring(1));
        }
        return current;
    }

    private static boolean contains(ArrayNode array, String value) {
        for (JsonNode element : array) {
            if (element.stringValue().equals(value)) {
                return true;
            }
        }
        return false;
    }
}
