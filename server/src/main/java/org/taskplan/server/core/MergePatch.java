package org.taskplan.server.core;

import java.util.Iterator;
import java.util.Map;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * JSON Merge Patch (RFC 7396) applied to a JSON object: a {@code null} member removes the field, an object member merges
 * recursively, any other value replaces the field (arrays included).
 */
public final class MergePatch {

    private MergePatch() {}

    /**
     * Applies {@code patch} to {@code target} in place and returns {@code target}.
     */
    public static ObjectNode apply(ObjectNode target, ObjectNode patch) {
        Iterator<Map.Entry<String, JsonNode>> fields = patch.properties().iterator();
        while (fields.hasNext()) {
            Map.Entry<String, JsonNode> field = fields.next();
            String name = field.getKey();
            JsonNode value = field.getValue();
            if (value.isNull()) {
                target.remove(name);
            } else if (value.isObject()) {
                JsonNode existing = target.get(name);
                ObjectNode child =
                        existing != null && existing.isObject() ? (ObjectNode) existing : target.putObject(name);
                apply(child, (ObjectNode) value);
            } else {
                target.set(name, value.deepCopy());
            }
        }
        return target;
    }
}
