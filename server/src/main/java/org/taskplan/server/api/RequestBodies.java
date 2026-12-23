package org.taskplan.server.api;

import org.taskplan.server.core.ApiExceptions.InvalidException;
import org.taskplan.server.core.ApiExceptions.PayloadTooLargeException;
import org.taskplan.server.core.ApiExceptions.VersionConflictException;
import org.taskplan.server.core.ResourceCodec;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/** Parsing of what a write request sends: its body and its version precondition. */
final class RequestBodies {

    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    private RequestBodies() {}

    /** A request body that must be one JSON object. */
    static ObjectNode parseObject(byte[] body) {
        if (body == null || body.length == 0) {
            throw new InvalidException("request body must be a JSON object");
        }
        if (body.length > ResourceCodec.DEFAULT_MAX_BODY_BYTES) {
            throw new PayloadTooLargeException(
                    "request body exceeds " + ResourceCodec.DEFAULT_MAX_BODY_BYTES + " bytes");
        }
        JsonNode node;
        try {
            node = MAPPER.readTree(body);
        } catch (JacksonException e) {
            throw new InvalidException("request body is not valid JSON: " + e.getOriginalMessage());
        }
        if (node == null || !node.isObject()) {
            throw new InvalidException("request body must be a JSON object");
        }
        return (ObjectNode) node;
    }

    /**
     * The version a write must find: from {@code If-Match}, or from a {@code version} body member; both must agree.
     *
     * @return the expected version, or null when the request carries no precondition
     */
    static Long expectedVersion(String ifMatch, JsonNode bodyVersion) {
        Long fromHeader = ifMatch == null ? null : parseEtag(ifMatch);
        Long fromBody = null;
        if (bodyVersion != null && !bodyVersion.isNull()) {
            if (!bodyVersion.isIntegralNumber() || !bodyVersion.canConvertToLong()) {
                throw new InvalidException("version must be an integer");
            }
            fromBody = bodyVersion.longValue();
        }
        if (fromHeader != null && fromBody != null && !fromHeader.equals(fromBody)) {
            throw new VersionConflictException("If-Match and the body version differ", null);
        }
        return fromHeader != null ? fromHeader : fromBody;
    }

    /** Parses a quoted version as sent in {@code If-Match}, e.g. {@code "42"}. */
    static long parseEtag(String value) {
        String version = value.trim();
        if (version.length() >= 2 && version.startsWith("\"") && version.endsWith("\"")) {
            version = version.substring(1, version.length() - 1);
        }
        if (!version.matches("\\d{1,18}")) {
            throw new InvalidException("If-Match must be the quoted version of the resource, got " + value);
        }
        return Long.parseLong(version);
    }

    /** The string member {@code field} of {@code body}, or null when it is absent or not a string. */
    static String textOf(ObjectNode body, String field) {
        JsonNode value = body.get(field);
        return value != null && value.isString() ? value.stringValue() : null;
    }
}
