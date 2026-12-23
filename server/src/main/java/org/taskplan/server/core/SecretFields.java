package org.taskplan.server.core;

import java.util.Map;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * The stored fields that never leave the server: the {@code secret} of a {@code webhook-subscription} (PRD.md, D13) and the
 * {@code secretHash} of an {@code api-key}. The store keeps them, because the server needs them; everything that shows a
 * stored resource to someone else goes through this class: responses, watch events, audit records, admission webhooks and
 * CEL rules.
 *
 * <p>Redact a resource once, where it is written out: a second pass over a redacted subscription would report that no
 * secret is set.
 */
public final class SecretFields {

    /** Stands for the value of a secret field in an audit patch, so the record still shows that the field changed. */
    static final String MASK = "(redacted)";

    /**
     * @param field the top-level body field that is hidden
     * @param setField the boolean shown instead, telling whether the field has a value, or null to show nothing
     */
    private record Secret(String field, String setField) {}

    private static final Map<String, Secret> BY_TYPE = Map.of(
            "webhook-subscription", new Secret("secret", "secretSet"),
            "api-key", new Secret("secretHash", null));

    private SecretFields() {}

    /** The form of a stored resource that may be shown; the resource itself when its type has no secret field. */
    public static Resource redact(Resource resource) {
        if (!BY_TYPE.containsKey(resource.type())) {
            return resource;
        }
        return new Resource(
                resource.type(),
                resource.plan(),
                resource.id(),
                resource.version(),
                resource.createdTime(),
                resource.updatedTime(),
                resource.createdBy(),
                resource.updatedBy(),
                resource.labels(),
                resource.expireTime(),
                redact(resource.type(), resource.body()),
                resource.ownerReferences(),
                resource.finalizers(),
                resource.deletionTime());
    }

    /**
     * The same for the JSON of a resource of {@code type}, its body or its wire form. Returns a copy when the type has a
     * secret field, else {@code document} itself; null stays null.
     */
    public static ObjectNode redact(String type, ObjectNode document) {
        Secret secret = BY_TYPE.get(type);
        if (secret == null || document == null) {
            return document;
        }
        ObjectNode shown = document.deepCopy();
        JsonNode removed = shown.remove(secret.field());
        if (secret.setField() != null) {
            shown.put(secret.setField(), removed != null && !removed.isNull());
        }
        return shown;
    }

    /**
     * The audit patch of a write to a resource of {@code type}, without secret values: whole documents (create and delete)
     * lose the field, and a change of the field keeps its operation with a mask as the value. Redacting twice changes
     * nothing more. Returns a copy when the type has a secret field, else {@code patch} itself.
     */
    static JsonNode redactPatch(String type, JsonNode patch) {
        Secret secret = BY_TYPE.get(type);
        if (secret == null || !(patch instanceof ArrayNode operations)) {
            return patch;
        }
        ArrayNode shown = operations.deepCopy();
        for (JsonNode node : shown) {
            if (!(node instanceof ObjectNode operation) || !operation.has("value")) {
                continue;
            }
            String path = operation.path("path").asString("");
            if (path.isEmpty() && operation.get("value") instanceof ObjectNode document) {
                boolean redacted =
                        !document.has(secret.field()) && (secret.setField() == null || document.has(secret.setField()));
                if (!redacted) {
                    operation.set("value", redact(type, document));
                }
            } else if (path.equals("/" + secret.field()) || path.startsWith("/" + secret.field() + "/")) {
                operation.put("value", MASK);
            }
        }
        return shown;
    }
}
