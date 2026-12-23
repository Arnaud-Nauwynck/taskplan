package org.taskplan.server.core;

import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.LinkedHashMap;
import java.util.Map;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * JSON mapping of {@link Resource}: the envelope fields and the body fields share one flat object, so
 * {@code {"type":"task","id":"...","title":"x"}} is a task with body {@code {"title":"x"}}.
 */
public final class ResourceCodec {

    /** Default limit for a client-sent request body (configurable at the HTTP layer). */
    public static final long DEFAULT_MAX_BODY_BYTES = 1L << 20;

    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    private ResourceCodec() {}

    /**
     * A client request body for create, replace or patch: the body fields plus the client-settable system fields.
     *
     * @param labels client-settable labels, or null when absent
     * @param expireTime client-settable expiry, or null when absent
     * @param body the remaining top-level fields
     */
    public record Input(Map<String, String> labels, Instant expireTime, ObjectNode body) {}

    /**
     * Parses a client request body. Server-owned fields ({@code type}, {@code plan}, {@code id}, {@code version},
     * times, principals) are rejected; {@code labels} and {@code expireTime} are accepted.
     *
     * @throws ResourceValidationException for an oversized, malformed or invalid body
     */
    public static Input parseInput(byte[] json, long maxBytes) {
        if (json.length > maxBytes) {
            throw new ResourceValidationException("request body exceeds " + maxBytes + " bytes");
        }
        JsonNode node;
        try {
            node = MAPPER.readTree(json);
        } catch (JacksonException e) {
            throw new ResourceValidationException("request body is not valid JSON: " + e.getOriginalMessage());
        }
        return parseInput(node);
    }

    /** Same as {@link #parseInput(byte[], long)} for an already parsed node. */
    public static Input parseInput(JsonNode node) {
        if (node == null || !node.isObject()) {
            throw new ResourceValidationException("request body must be a JSON object");
        }
        ObjectNode body = MAPPER.createObjectNode();
        Map<String, String> labels = null;
        Instant expireTime = null;
        for (Map.Entry<String, JsonNode> field : node.properties()) {
            String name = field.getKey();
            JsonNode value = field.getValue();
            if (Resource.SERVER_FIELDS.contains(name)) {
                throw new ResourceValidationException("field '" + name + "' is set by the server and cannot be sent");
            }
            switch (name) {
                case "labels" -> labels = parseLabels(value);
                case "expireTime" -> expireTime = parseTime(value, "expireTime");
                default -> body.set(name, value);
            }
        }
        return new Input(labels, expireTime, body);
    }

    /** Parses a stored document (written by {@link #toJson(Resource)}) back into a resource. */
    public static Resource fromJson(byte[] json) {
        JsonNode node;
        try {
            node = MAPPER.readTree(json);
        } catch (JacksonException e) {
            throw new ResourceValidationException("stored resource is not valid JSON: " + e.getOriginalMessage());
        }
        if (node == null || !node.isObject()) {
            throw new ResourceValidationException("stored resource must be a JSON object");
        }
        ObjectNode body = MAPPER.createObjectNode();
        for (Map.Entry<String, JsonNode> field : node.properties()) {
            if (!Resource.SYSTEM_FIELDS.contains(field.getKey())) {
                body.set(field.getKey(), field.getValue());
            }
        }
        return new Resource(
                text(node, "type"),
                text(node, "plan"),
                text(node, "id"),
                longValue(node, "version"),
                parseTime(required(node, "createdTime"), "createdTime"),
                parseTime(required(node, "updatedTime"), "updatedTime"),
                text(node, "createdBy"),
                text(node, "updatedBy"),
                parseLabels(node.get("labels")),
                node.hasNonNull("expireTime") ? parseTime(node.get("expireTime"), "expireTime") : null,
                body);
    }

    /** Serializes a resource as one flat JSON object: system fields first, then body fields. */
    public static String toJson(Resource resource) {
        ObjectNode out = MAPPER.createObjectNode();
        out.put("type", resource.type());
        out.put("plan", resource.plan());
        out.put("id", resource.id());
        out.put("version", resource.version());
        out.put("createdTime", resource.createdTime().toString());
        out.put("updatedTime", resource.updatedTime().toString());
        out.put("createdBy", resource.createdBy());
        out.put("updatedBy", resource.updatedBy());
        if (!resource.labels().isEmpty()) {
            ObjectNode labels = out.putObject("labels");
            resource.labels().forEach(labels::put);
        }
        if (resource.expireTime() != null) {
            out.put("expireTime", resource.expireTime().toString());
        }
        for (Map.Entry<String, JsonNode> field : resource.body().properties()) {
            out.set(field.getKey(), field.getValue());
        }
        return MAPPER.writeValueAsString(out);
    }

    /** Parses a client-sent labels object (string values only), checking the key and value rules. */
    public static Map<String, String> parseLabels(JsonNode value) {
        if (value == null || value.isNull()) {
            return Map.of();
        }
        if (!value.isObject()) {
            throw new ResourceValidationException("labels must be a JSON object of strings");
        }
        Map<String, String> labels = new LinkedHashMap<>();
        for (Map.Entry<String, JsonNode> entry : value.properties()) {
            if (!entry.getValue().isString()) {
                throw new ResourceValidationException("label '" + entry.getKey() + "' must have a string value");
            }
            labels.put(entry.getKey(), entry.getValue().stringValue());
        }
        return ResourceNames.checkLabels(labels);
    }

    /** Parses an ISO-8601 UTC string field such as {@code expireTime}. */
    public static Instant parseTime(JsonNode value, String field) {
        if (value == null || !value.isString()) {
            throw new ResourceValidationException(field + " must be an ISO-8601 UTC string");
        }
        try {
            return Instant.parse(value.stringValue());
        } catch (DateTimeParseException e) {
            throw new ResourceValidationException(field + " must be an ISO-8601 UTC string");
        }
    }

    private static JsonNode required(JsonNode node, String field) {
        JsonNode value = node.get(field);
        if (value == null) {
            throw new ResourceValidationException("stored resource is missing '" + field + "'");
        }
        return value;
    }

    private static String text(JsonNode node, String field) {
        JsonNode value = required(node, field);
        if (!value.isString()) {
            throw new ResourceValidationException("stored field '" + field + "' must be a string");
        }
        return value.stringValue();
    }

    private static long longValue(JsonNode node, String field) {
        JsonNode value = required(node, field);
        if (!value.canConvertToLong()) {
            throw new ResourceValidationException("stored field '" + field + "' must be an integer");
        }
        return value.longValue();
    }
}
