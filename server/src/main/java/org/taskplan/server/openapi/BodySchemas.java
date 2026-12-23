package org.taskplan.server.openapi;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * Moves the body schema of a type into the components of an OpenAPI document.
 *
 * <p>A registered schema is a document of its own, so its local references ({@code #/$defs/x}) are rewritten to point into
 * the component. A schema that sets its own scope ({@code $id}, anchors, dynamic references) is instead given an
 * {@code $id}, which keeps its references as they are.
 */
final class BodySchemas {

    /** Keywords whose value is one schema. */
    private static final Set<String> SCHEMA = Set.of(
            "additionalProperties",
            "contains",
            "contentSchema",
            "else",
            "if",
            "items",
            "not",
            "propertyNames",
            "then",
            "unevaluatedItems",
            "unevaluatedProperties");

    /** Keywords whose value is an array of schemas. */
    private static final Set<String> SCHEMA_ARRAY = Set.of("allOf", "anyOf", "oneOf", "prefixItems");

    /** Keywords whose value maps names to schemas. */
    private static final Set<String> SCHEMA_MAP =
            Set.of("$defs", "definitions", "dependentSchemas", "patternProperties", "properties");

    private static final List<String> SCOPING = List.of("$id", "$anchor", "$dynamicAnchor", "$dynamicRef");

    private BodySchemas() {}

    /**
     * The component for the body of type {@code type}.
     *
     * @param schema the registered schema, or null when the type is schemaless; not modified
     * @param pointer where the component will live, e.g. {@code #/components/schemas/Task_Body}
     */
    static ObjectNode component(String type, ObjectNode schema, String pointer) {
        if (schema == null) {
            return JsonMapper.shared().createObjectNode().put("type", "object");
        }
        ObjectNode component = schema.deepCopy();
        if (ownsScope(component)) {
            if (!component.has("$id")) {
                component.put("$id", "urn:taskplan:type:" + type);
            }
            return component;
        }
        component.remove("$schema"); // only allowed at the root of a schema document
        forEachSchema(component, node -> {
            JsonNode ref = node.get("$ref");
            if (ref != null && ref.isString() && ref.stringValue().startsWith("#")) {
                node.put("$ref", pointer + ref.stringValue().substring(1));
            }
        });
        return component;
    }

    /**
     * A flat object schema with the members of {@code envelope} and the body fields {@code component} declares. The
     * result never rejects a valid resource, but it is looser than the body schema: rules that look at the whole object
     * (such as {@code oneOf} or {@code patternProperties}) would also see the envelope members, so they are left out.
     */
    static ObjectNode merge(ObjectNode envelope, ObjectNode component) {
        ObjectNode merged = envelope.deepCopy();
        if (ownsScope(component)) {
            return merged; // copied fields would resolve their references in the wrong scope
        }
        ObjectNode properties = (ObjectNode) merged.get("properties");
        JsonNode bodyProperties = component.get("properties");
        if (bodyProperties != null) {
            for (Map.Entry<String, JsonNode> property : bodyProperties.properties()) {
                if (!properties.has(property.getKey())) {
                    properties.set(property.getKey(), property.getValue().deepCopy());
                }
            }
        }
        Set<String> required = new LinkedHashSet<>();
        merged.path("required").forEach(name -> required.add(name.stringValue()));
        component.path("required").forEach(name -> required.add(name.stringValue()));
        if (!required.isEmpty()) {
            ArrayNode names = merged.putArray("required");
            required.forEach(names::add);
        }
        if (component.has("additionalProperties") && !component.has("patternProperties")) {
            merged.set(
                    "additionalProperties",
                    component.get("additionalProperties").deepCopy());
        }
        return merged;
    }

    private static boolean ownsScope(ObjectNode schema) {
        boolean[] found = new boolean[1];
        forEachSchema(schema, node -> found[0] |= SCOPING.stream().anyMatch(node::has));
        return found[0];
    }

    /** Visits {@code node} and its subschemas; values that only look like schemas (const, enum, default) are skipped. */
    private static void forEachSchema(JsonNode node, Consumer<ObjectNode> visitor) {
        if (!(node instanceof ObjectNode schema)) {
            return; // a boolean schema
        }
        visitor.accept(schema);
        for (Map.Entry<String, JsonNode> keyword : schema.properties()) {
            JsonNode value = keyword.getValue();
            if (SCHEMA.contains(keyword.getKey())) {
                forEachSchema(value, visitor);
            } else if (SCHEMA_ARRAY.contains(keyword.getKey())
                    || (SCHEMA_MAP.contains(keyword.getKey()) && value.isObject())) {
                value.forEach(child -> forEachSchema(child, visitor));
            }
        }
    }
}
