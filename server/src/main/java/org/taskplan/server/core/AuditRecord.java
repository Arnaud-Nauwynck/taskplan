package org.taskplan.server.core;

import java.time.Instant;
import java.time.format.DateTimeParseException;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * One entry of the immutable audit log: a single write to a resource (PRD-technical.md, Audit log). Every committed
 * mutation appends exactly one record in the same atomic write as the resource itself, and records are never changed
 * or removed by event compaction.
 *
 * @param revision global revision of the write; equals the version of the event the write produced
 * @param time server time of the write
 * @param actor principal that performed the write
 * @param verb {@code create}, {@code replace}, {@code patch} or {@code delete}
 * @param type resource type
 * @param plan plan path of the resource
 * @param id resource id
 * @param patch the change: an RFC 6902 JSON Patch from the old document to the new one (see {@link JsonDiff}); for a
 *     create, one {@code add} at the root carrying the new document; for a delete, one {@code remove} at the root
 *     carrying the removed document in {@code value}. Secret values are taken out when the record is built, which covers
 *     new records and older ones read back from storage (see {@link SecretFields})
 * @param requestId correlation id of the request, or null when the write was not made by a request
 * @param impersonatedBy the authenticated principal when the write was made with {@code Taskplan-As}, in which case
 *     {@code actor} is the impersonated one; else null
 */
public record AuditRecord(
        long revision,
        Instant time,
        String actor,
        String verb,
        String type,
        String plan,
        String id,
        JsonNode patch,
        String requestId,
        String impersonatedBy) {

    /** Verb of a create. */
    public static final String CREATE = "create";

    /** Verb of a full replace. */
    public static final String REPLACE = "replace";

    /** Verb of a merge-patch. */
    public static final String PATCH = "patch";

    /** Verb of a delete, including the removal of an expired resource. */
    public static final String DELETE = "delete";

    private static final JsonMapper JSON = JsonMapper.builder().build();

    public AuditRecord {
        patch = patch == null
                ? JSON.createArrayNode()
                : SecretFields.redactPatch(type, patch).deepCopy();
    }

    /** The record as JSON, the shape served by the audit endpoint. */
    public ObjectNode toJsonNode() {
        ObjectNode node = JSON.createObjectNode();
        node.put("revision", revision);
        node.put("time", time.toString());
        node.put("actor", actor);
        node.put("verb", verb);
        node.put("type", type);
        node.put("plan", plan);
        node.put("id", id);
        node.set("patch", patch.deepCopy());
        if (requestId == null) {
            node.putNull("requestId");
        } else {
            node.put("requestId", requestId);
        }
        if (impersonatedBy != null) {
            node.put("impersonatedBy", impersonatedBy);
        }
        return node;
    }

    /** Reads a record written by {@link #toJsonNode()}. */
    public static AuditRecord fromJsonNode(JsonNode node) {
        try {
            JsonNode requestId = node.get("requestId");
            JsonNode impersonatedBy = node.get("impersonatedBy");
            return new AuditRecord(
                    node.get("revision").longValue(),
                    Instant.parse(node.get("time").stringValue()),
                    node.get("actor").stringValue(),
                    node.get("verb").stringValue(),
                    node.get("type").stringValue(),
                    node.get("plan").stringValue(),
                    node.get("id").stringValue(),
                    node.get("patch"),
                    requestId == null || requestId.isNull() ? null : requestId.stringValue(),
                    impersonatedBy == null || impersonatedBy.isNull() ? null : impersonatedBy.stringValue());
        } catch (DateTimeParseException | NullPointerException e) {
            throw new IllegalArgumentException("malformed audit record: " + e.getMessage(), e);
        }
    }

    /** Serialises the record as one JSON line (no trailing newline). */
    public String toJsonLine() {
        try {
            return JSON.writeValueAsString(toJsonNode());
        } catch (JacksonException e) {
            throw new IllegalStateException(e);
        }
    }
}
