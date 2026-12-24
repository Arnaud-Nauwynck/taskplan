package org.taskplan.server.core;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;
import java.util.stream.Collectors;
import org.taskplan.server.core.ApiExceptions.InvalidException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * A resource type as registered by a {@code type} resource (PRD.md, Built-in type: type). The name is the resource id.
 * Parsing checks the shape of the definition; cross-checks against other types and against the previous definition
 * are done by {@link TypeCatalog}.
 *
 * @param name the type name, the id of its {@code type} resource
 * @param idStrategy how ids of the type are chosen
 * @param idPattern for name ids, the pattern a client id must match; null uses the default id rules
 * @param scope where resources of the type live
 * @param schema JSON Schema of the body, or null when the type is schemaless
 * @param indexedFields body paths usable in field selectors and sort
 * @param textFields body fields searched by full-text search
 * @param printerColumns columns of the CLI table and UI grid
 * @param references body fields holding ids of other resources
 * @param builtin true for types shipped with the server
 */
public record TypeDefinition(
        String name,
        IdStrategy idStrategy,
        String idPattern,
        Scope scope,
        ObjectNode schema,
        List<String> indexedFields,
        List<String> textFields,
        List<PrinterColumn> printerColumns,
        List<Reference> references,
        boolean builtin) {

    /** Type name rule of PRD.md, Built-in type: type. */
    public static final Pattern NAME = Pattern.compile("[a-z][a-z0-9-]{0,62}");

    private static final Set<String> PRINTER_TYPES = Set.of("string", "integer", "number", "boolean", "date");

    /** How ids of a type are chosen. */
    public enum IdStrategy {
        /** Server-generated day id {@code yyyy-mm-dd:N}. */
        DAY("day"),
        /** Client-provided name id. */
        NAME("name");

        private final String wire;

        IdStrategy(String wire) {
            this.wire = wire;
        }

        public String wire() {
            return wire;
        }
    }

    /** Where resources of a type live. */
    public enum Scope {
        /** In one plan and its sub-plans. */
        PLAN("plan"),
        /** Only in the root plan, visible server-wide. */
        ROOT("root");

        private final String wire;

        Scope(String wire) {
            this.wire = wire;
        }

        public String wire() {
            return wire;
        }
    }

    /** A table column: CLI output and UI grid. */
    public record PrinterColumn(String name, String jsonPath, String type) {}

    /** A body field that holds the id of a resource of {@code targetType}. */
    public record Reference(String field, String targetType, boolean many) {}

    public TypeDefinition {
        indexedFields = List.copyOf(indexedFields);
        textFields = List.copyOf(textFields);
        printerColumns = List.copyOf(printerColumns);
        references = List.copyOf(references);
    }

    /**
     * Reads and checks the shape of a {@code type} resource.
     *
     * @throws InvalidException {@code invalid_type} (422) for a malformed definition
     */
    public static TypeDefinition parse(Resource resource) {
        String name = resource.id();
        if (!NAME.matcher(name).matches()) {
            throw invalid("type name must match [a-z][a-z0-9-]{0,62}, got '" + name + "'");
        }
        ObjectNode body = resource.body();
        IdStrategy strategy = null;
        for (IdStrategy candidate : IdStrategy.values()) {
            if (candidate.wire().equals(string(body, "idStrategy", true))) {
                strategy = candidate;
            }
        }
        if (strategy == null) {
            throw invalid("idStrategy must be 'day' or 'name'");
        }
        String idPattern = string(body, "idPattern", false);
        if (idPattern != null) {
            if (strategy != IdStrategy.NAME) {
                throw invalid("idPattern applies only to idStrategy 'name'");
            }
            try {
                Pattern.compile(idPattern);
            } catch (PatternSyntaxException e) {
                throw invalid("idPattern is not a valid regular expression: " + e.getDescription());
            }
        }
        Scope scope = null;
        for (Scope candidate : Scope.values()) {
            if (candidate.wire().equals(string(body, "scope", true))) {
                scope = candidate;
            }
        }
        if (scope == null) {
            throw invalid("scope must be 'plan' or 'root'");
        }
        ObjectNode schema = null;
        JsonNode schemaNode = body.get("schema");
        if (schemaNode != null && !schemaNode.isNull()) {
            if (!schemaNode.isObject()) {
                throw invalid("schema must be a JSON Schema object");
            }
            schema = (ObjectNode) schemaNode;
        }
        return new TypeDefinition(
                name,
                strategy,
                idPattern,
                scope,
                schema,
                stringList(body, "indexedFields"),
                stringList(body, "textFields"),
                printerColumns(body),
                references(body),
                bool(body, "builtin"));
    }

    /** The top-level body property a path such as {@code blockedBy[]} or {@code a.b} starts with. */
    public static String topLevel(String path) {
        int cut = path.length();
        for (char c : new char[] {'.', '['}) {
            int at = path.indexOf(c);
            if (at >= 0 && at < cut) {
                cut = at;
            }
        }
        return path.substring(0, cut);
    }

    /** Top-level property names declared by {@link #schema()}, or null when schemaless. */
    public Set<String> schemaProperties() {
        if (schema == null) {
            return null;
        }
        JsonNode properties = schema.get("properties");
        if (properties == null || !properties.isObject()) {
            return Set.of();
        }
        return properties.propertyNames().stream().collect(Collectors.toUnmodifiableSet());
    }

    /**
     * How the body field at {@code path} compares in field selectors: a number when the schema types it {@code number} or
     * {@code integer}, a time for a {@code date-time} string, else text, also for a schemaless type and an undeclared
     * property.
     */
    public Selectors.Kind fieldKind(String path) {
        JsonNode node = schema;
        for (String segment : path.split("\\.")) {
            node = node == null ? null : resolve(node).path("properties").get(segment);
        }
        if (node == null) {
            return Selectors.Kind.TEXT;
        }
        node = resolve(node);
        JsonNode type = node.path("type");
        Set<String> types = new HashSet<>();
        if (type.isArray()) {
            type.forEach(item -> types.add(item.asString("")));
        } else {
            types.add(type.asString(""));
        }
        types.remove("null");
        types.remove("");
        if (!types.isEmpty() && Set.of("number", "integer").containsAll(types)) {
            return Selectors.Kind.NUMBER;
        }
        boolean dateTime = "date-time".equals(node.path("format").asString(""));
        return dateTime && types.equals(Set.of("string")) ? Selectors.Kind.TIME : Selectors.Kind.TEXT;
    }

    /** {@code node}, or what its local {@code $ref} names. */
    private JsonNode resolve(JsonNode node) {
        JsonNode current = node;
        // bounded, so that a reference cycle ends
        for (int i = 0; i < 8; i++) {
            String ref = current.path("$ref").asString("");
            if (!ref.startsWith("#/")) {
                break;
            }
            current = schema.at(ref.substring(1));
        }
        return current;
    }

    private static String string(JsonNode body, String field, boolean required) {
        JsonNode value = body.get(field);
        if (value == null || value.isNull()) {
            if (required) {
                throw invalid("'" + field + "' is required");
            }
            return null;
        }
        if (!value.isString()) {
            throw invalid("'" + field + "' must be a string");
        }
        return value.stringValue();
    }

    private static boolean bool(JsonNode body, String field) {
        JsonNode value = body.get(field);
        if (value == null || value.isNull()) {
            return false;
        }
        if (!value.isBoolean()) {
            throw invalid("'" + field + "' must be a boolean");
        }
        return value.booleanValue();
    }

    private static List<String> stringList(JsonNode body, String field) {
        JsonNode value = body.get(field);
        if (value == null || value.isNull()) {
            return List.of();
        }
        if (!value.isArray()) {
            throw invalid("'" + field + "' must be an array of strings");
        }
        List<String> out = new ArrayList<>();
        for (JsonNode item : value) {
            if (!item.isString() || item.stringValue().isBlank()) {
                throw invalid("'" + field + "' must be an array of non-empty strings");
            }
            out.add(item.stringValue());
        }
        return out;
    }

    private static List<PrinterColumn> printerColumns(JsonNode body) {
        List<PrinterColumn> out = new ArrayList<>();
        for (JsonNode item : objects(body, "printerColumns")) {
            String type = string(item, "type", true);
            if (!PRINTER_TYPES.contains(type)) {
                throw invalid("printer column type must be one of " + PRINTER_TYPES + ", got '" + type + "'");
            }
            out.add(new PrinterColumn(string(item, "name", true), string(item, "jsonPath", true), type));
        }
        return out;
    }

    private static List<Reference> references(JsonNode body) {
        List<Reference> out = new ArrayList<>();
        for (JsonNode item : objects(body, "references")) {
            String target = string(item, "targetType", true);
            if (!NAME.matcher(target).matches()) {
                throw invalid("reference targetType must be a type name, got '" + target + "'");
            }
            out.add(new Reference(string(item, "field", true), target, bool(item, "many")));
        }
        return out;
    }

    private static List<JsonNode> objects(JsonNode body, String field) {
        JsonNode value = body.get(field);
        if (value == null || value.isNull()) {
            return List.of();
        }
        if (!value.isArray()) {
            throw invalid("'" + field + "' must be an array of objects");
        }
        List<JsonNode> out = new ArrayList<>();
        for (JsonNode item : value) {
            if (!item.isObject()) {
                throw invalid("'" + field + "' must be an array of objects");
            }
            out.add(item);
        }
        return out;
    }

    private static InvalidException invalid(String detail) {
        return new InvalidException(ErrorCode.INVALID_TYPE, detail, List.of());
    }
}
