package org.taskplan.server.admission;

import org.taskplan.server.core.ApiExceptions.AdmissionDeniedException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * Applies an RFC 6902 JSON Patch to the object of a mutating hook. The input is never modified; the result is a patched
 * copy. A malformed patch or one that does not apply is a bug in the hook, reported as an internal error naming the hook.
 */
final class JsonPatch {

    private JsonPatch() {}

    /**
     * @return the patched copy of {@code doc}; it must still be a JSON object
     * @throws AdmissionDeniedException (status 500) when the patch is malformed or does not apply
     */
    static ObjectNode apply(ObjectNode doc, ArrayNode ops, String hook) {
        JsonNode result = doc.deepCopy();
        for (JsonNode op : ops) {
            result = applyOne(result, op, hook);
        }
        if (!result.isObject()) {
            throw failure(hook, "the patched object must remain a JSON object");
        }
        return (ObjectNode) result;
    }

    private static JsonNode applyOne(JsonNode root, JsonNode op, String hook) {
        if (!op.isObject()) {
            throw failure(hook, "each patch operation must be a JSON object");
        }
        String kind = text(op, "op", hook);
        String path = text(op, "path", hook);
        return switch (kind) {
            case "add" -> add(root, path, value(op, hook), hook);
            case "replace" -> {
                resolve(root, path, hook);
                yield replace(root, path, value(op, hook), hook);
            }
            case "remove" -> {
                resolve(root, path, hook);
                yield remove(root, path, hook);
            }
            case "copy" -> {
                String from = text(op, "from", hook);
                JsonNode copied = resolve(root, from, hook).deepCopy();
                yield add(root, path, copied, hook);
            }
            case "move" -> {
                String from = text(op, "from", hook);
                JsonNode moved = resolve(root, from, hook).deepCopy();
                JsonNode without = remove(root, from, hook);
                yield add(without, path, moved, hook);
            }
            case "test" -> {
                if (!resolve(root, path, hook).equals(value(op, hook))) {
                    throw failure(hook, "test operation failed at " + path);
                }
                yield root;
            }
            default -> throw failure(hook, "unknown patch operation '" + kind + "'");
        };
    }

    private static JsonNode add(JsonNode root, String path, JsonNode value, String hook) {
        String[] tokens = tokens(path, hook);
        if (tokens.length == 0) {
            return value;
        }
        JsonNode parent = resolve(root, parentPath(tokens), hook);
        String last = tokens[tokens.length - 1];
        if (parent.isObject()) {
            ((ObjectNode) parent).set(last, value);
        } else if (parent.isArray()) {
            ArrayNode array = (ArrayNode) parent;
            if (last.equals("-")) {
                array.add(value);
            } else {
                int index = index(last, hook);
                if (index > array.size()) {
                    throw failure(hook, "array index " + index + " is out of bounds at " + path);
                }
                array.insert(index, value);
            }
        } else {
            throw failure(hook, "cannot add below a scalar at " + path);
        }
        return root;
    }

    private static JsonNode replace(JsonNode root, String path, JsonNode value, String hook) {
        String[] tokens = tokens(path, hook);
        if (tokens.length == 0) {
            return value;
        }
        JsonNode parent = resolve(root, parentPath(tokens), hook);
        String last = tokens[tokens.length - 1];
        if (parent.isObject()) {
            ((ObjectNode) parent).set(last, value);
        } else {
            ((ArrayNode) parent).set(index(last, hook), value);
        }
        return root;
    }

    private static JsonNode remove(JsonNode root, String path, String hook) {
        String[] tokens = tokens(path, hook);
        if (tokens.length == 0) {
            throw failure(hook, "the whole object cannot be removed");
        }
        JsonNode parent = resolve(root, parentPath(tokens), hook);
        String last = tokens[tokens.length - 1];
        if (parent.isObject()) {
            ((ObjectNode) parent).remove(last);
        } else {
            ((ArrayNode) parent).remove(index(last, hook));
        }
        return root;
    }

    /** The node at {@code path}; a missing member or index is a failed patch. */
    private static JsonNode resolve(JsonNode root, String path, String hook) {
        JsonNode node = root;
        for (String token : tokens(path, hook)) {
            JsonNode next;
            if (node.isObject()) {
                next = node.get(token);
            } else if (node.isArray()) {
                int index = index(token, hook);
                next = index < node.size() ? node.get(index) : null;
            } else {
                next = null;
            }
            if (next == null) {
                throw failure(hook, "no value at " + path);
            }
            node = next;
        }
        return node;
    }

    private static String parentPath(String[] tokens) {
        StringBuilder parent = new StringBuilder();
        for (int i = 0; i < tokens.length - 1; i++) {
            parent.append('/').append(tokens[i].replace("~1", "/").replace("~0", "~"));
        }
        return parent.toString();
    }

    /** RFC 6901 reference tokens of a JSON pointer. */
    private static String[] tokens(String pointer, String hook) {
        if (pointer.isEmpty()) {
            return new String[0];
        }
        if (pointer.charAt(0) != '/') {
            throw failure(hook, "JSON pointer must start with '/': " + pointer);
        }
        String[] raw = pointer.substring(1).split("/", -1);
        String[] tokens = new String[raw.length];
        for (int i = 0; i < raw.length; i++) {
            tokens[i] = raw[i].replace("~1", "/").replace("~0", "~");
        }
        return tokens;
    }

    private static int index(String token, String hook) {
        if (!token.matches("0|[1-9][0-9]*")) {
            throw failure(hook, "'" + token + "' is not an array index");
        }
        try {
            return Integer.parseInt(token);
        } catch (NumberFormatException e) {
            throw failure(hook, "array index out of range: " + token);
        }
    }

    private static String text(JsonNode op, String field, String hook) {
        JsonNode value = op.get(field);
        if (value == null || !value.isString()) {
            throw failure(hook, "patch operation needs a string '" + field + "'");
        }
        return value.stringValue();
    }

    private static JsonNode value(JsonNode op, String hook) {
        JsonNode value = op.get("value");
        if (value == null) {
            throw failure(hook, "patch operation needs a 'value'");
        }
        return value.deepCopy();
    }

    private static AdmissionDeniedException failure(String hook, String detail) {
        return new AdmissionDeniedException(
                500, hook, "admission hook '" + hook + "' returned an invalid patch: " + detail);
    }
}
