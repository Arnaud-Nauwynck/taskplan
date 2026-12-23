package org.taskplan.server.core;

import java.util.Iterator;
import java.util.Map;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * RFC 6902 JSON Patch diff between two documents, used for the audit log. Objects are compared member by member (recursing
 * into members present on both sides), and any other difference replaces the value as a whole. Applying the result to
 * {@code old} yields {@code new}; the diff is not always minimal (arrays are replaced whole).
 */
public final class JsonDiff {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private JsonDiff() {}

    /** The patch turning {@code before} into {@code after}; empty when they are equal. */
    public static ArrayNode diff(JsonNode before, JsonNode after) {
        ArrayNode ops = JSON.createArrayNode();
        diff("", before, after, ops);
        return ops;
    }

    private static void diff(String path, JsonNode before, JsonNode after, ArrayNode ops) {
        if (before.equals(after)) {
            return;
        }
        if (before.isObject() && after.isObject()) {
            for (Iterator<Map.Entry<String, JsonNode>> it = before.properties().iterator(); it.hasNext(); ) {
                Map.Entry<String, JsonNode> member = it.next();
                String childPath = path + "/" + escape(member.getKey());
                JsonNode replacement = after.get(member.getKey());
                if (replacement == null) {
                    ops.addObject().put("op", "remove").put("path", childPath);
                } else {
                    diff(childPath, member.getValue(), replacement, ops);
                }
            }
            for (Iterator<Map.Entry<String, JsonNode>> it = after.properties().iterator(); it.hasNext(); ) {
                Map.Entry<String, JsonNode> member = it.next();
                if (before.get(member.getKey()) == null) {
                    ObjectNode op = ops.addObject();
                    op.put("op", "add");
                    op.put("path", path + "/" + escape(member.getKey()));
                    op.set("value", member.getValue().deepCopy());
                }
            }
            return;
        }
        ObjectNode op = ops.addObject();
        op.put("op", "replace");
        op.put("path", path);
        op.set("value", after.deepCopy());
    }

    /** The RFC 6901 escaping of one reference token. */
    static String escape(String token) {
        return token.replace("~", "~0").replace("/", "~1");
    }
}
