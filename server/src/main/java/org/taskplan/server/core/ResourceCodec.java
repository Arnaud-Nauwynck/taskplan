package org.taskplan.server.core;

import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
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
     * @param ownerReferences client-settable owners, or null when absent
     * @param finalizers client-settable finalizers, or null when absent
     */
    public record Input(
            Map<String, String> labels,
            Instant expireTime,
            ObjectNode body,
            List<OwnerReference> ownerReferences,
            List<String> finalizers) {

        /** An input without owners or finalizers. */
        public Input(Map<String, String> labels, Instant expireTime, ObjectNode body) {
            this(labels, expireTime, body, null, null);
        }
    }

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
        List<OwnerReference> ownerReferences = null;
        List<String> finalizers = null;
        for (Map.Entry<String, JsonNode> field : node.properties()) {
            String name = field.getKey();
            JsonNode value = field.getValue();
            if (Resource.SERVER_FIELDS.contains(name)) {
                throw new ResourceValidationException("field '" + name + "' is set by the server and cannot be sent");
            }
            switch (name) {
                case "labels" -> labels = parseLabels(value);
                case "expireTime" -> expireTime = parseTime(value, "expireTime");
                case "ownerReferences" -> ownerReferences = parseOwnerReferences(value);
                case "finalizers" -> finalizers = parseFinalizers(value);
                default -> body.set(name, value);
            }
        }
        return new Input(labels, expireTime, body, ownerReferences, finalizers);
    }

    /** Parses a client-sent {@code ownerReferences} array of {@code {type, id}} objects; null or absent gives an empty list. */
    public static List<OwnerReference> parseOwnerReferences(JsonNode value) {
        if (value == null || value.isNull()) {
            return List.of();
        }
        if (!value.isArray()) {
            throw new ResourceValidationException("ownerReferences must be a JSON array");
        }
        List<OwnerReference> owners = new ArrayList<>();
        for (JsonNode item : value) {
            if (!item.isObject()
                    || !item.hasNonNull("type")
                    || !item.hasNonNull("id")
                    || !item.get("type").isString()
                    || !item.get("id").isString()) {
                throw new ResourceValidationException(
                        "each ownerReferences entry must be {\"type\": string, \"id\": string}");
            }
            owners.add(new OwnerReference(
                    item.get("type").stringValue(), item.get("id").stringValue()));
        }
        return List.copyOf(owners);
    }

    /** Parses a client-sent {@code finalizers} array of strings; null or absent gives an empty list. */
    public static List<String> parseFinalizers(JsonNode value) {
        if (value == null || value.isNull()) {
            return List.of();
        }
        if (!value.isArray()) {
            throw new ResourceValidationException("finalizers must be a JSON array of strings");
        }
        List<String> names = new ArrayList<>();
        for (JsonNode item : value) {
            if (!item.isString()) {
                throw new ResourceValidationException("finalizers must be a JSON array of strings");
            }
            names.add(item.stringValue());
        }
        return List.copyOf(names);
    }

    /** Parses a stored document (written by {@link #toJson(Resource)}) back into a resource. */
    public static Resource fromJson(byte[] json) {
        JsonNode node;
        try {
            node = MAPPER.readTree(json);
        } catch (JacksonException e) {
            throw new ResourceValidationException("stored resource is not valid JSON: " + e.getOriginalMessage());
        }
        return fromNode(node);
    }

    /** Same as {@link #fromJson(byte[])} for an already parsed document. */
    static Resource fromNode(JsonNode node) {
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
                body,
                parseOwnerReferences(node.get("ownerReferences")),
                parseFinalizers(node.get("finalizers")),
                node.hasNonNull("deletionTime") ? parseTime(node.get("deletionTime"), "deletionTime") : null);
    }

    /** Serializes a resource as one flat JSON object: system fields first, then body fields. */
    public static String toJson(Resource resource) {
        return MAPPER.writeValueAsString(toNode(resource));
    }

    /** The flat JSON object of {@link #toJson(Resource)}, as a tree that the caller may change. */
    public static ObjectNode toNode(Resource resource) {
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
        if (!resource.ownerReferences().isEmpty()) {
            ArrayNode owners = out.putArray("ownerReferences");
            for (OwnerReference owner : resource.ownerReferences()) {
                owners.addObject().put("type", owner.type()).put("id", owner.id());
            }
        }
        if (!resource.finalizers().isEmpty()) {
            ArrayNode names = out.putArray("finalizers");
            resource.finalizers().forEach(names::add);
        }
        if (resource.deletionTime() != null) {
            out.put("deletionTime", resource.deletionTime().toString());
        }
        for (Map.Entry<String, JsonNode> field : resource.body().properties()) {
            out.set(field.getKey(), field.getValue());
        }
        return out;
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

    /** The first and the last {@code expireTime} a write may set: the years RFC 3339 can write. */
    private static final Instant MIN_EXPIRE_TIME = Instant.parse("0000-01-01T00:00:00Z");

    private static final Instant MAX_EXPIRE_TIME = Instant.parse("9999-12-31T23:59:59.999999999Z");

    /**
     * Checks that an {@code expireTime} a write sets is within the years 0000 to 9999.
     *
     * @throws ApiExceptions.InvalidException {@code schema_violation} (422)
     */
    public static void checkExpireTime(Instant expireTime) {
        if (expireTime != null && (expireTime.isBefore(MIN_EXPIRE_TIME) || expireTime.isAfter(MAX_EXPIRE_TIME))) {
            throw new ApiExceptions.InvalidException(
                    ErrorCode.SCHEMA_VIOLATION,
                    "expireTime must be within the years 0000 to 9999",
                    List.of(new ApiException.FieldError("/expireTime", "'" + expireTime + "' is out of range")));
        }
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
