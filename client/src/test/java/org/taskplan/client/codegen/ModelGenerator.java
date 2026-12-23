package org.taskplan.client.codegen;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import tools.jackson.databind.JsonNode;

/**
 * Generates the records of {@code org.taskplan.client.model}, and their native-image reflection configuration, from the
 * component schemas of {@code api/openapi.json}. Every object schema with properties becomes a record, except the
 * {@code _Body} ones, whose fields the server already merged into the resource schemas.
 *
 * <p>A generator of our own rather than openapi-generator: the CLI and runner need only typed models, with no HTTP
 * client, no reflection beyond the records and no dependency beyond Jackson.
 */
final class ModelGenerator {

    static final String PACKAGE = "org.taskplan.client.model";

    private static final String SCHEMAS = "#/components/schemas/";
    private static final String EXTRAS = "additionalProperties";
    private static final String HEADER = "// Generated from api/openapi.json by `make codegen`. Do not edit.\n";

    /** Names a record component cannot have. */
    private static final Set<String> RESERVED = Set.of(
            "abstract",
            "assert",
            "boolean",
            "break",
            "byte",
            "case",
            "catch",
            "char",
            "class",
            "const",
            "continue",
            "default",
            "do",
            "double",
            "else",
            "enum",
            "extends",
            "false",
            "final",
            "finally",
            "float",
            "for",
            "goto",
            "if",
            "implements",
            "import",
            "instanceof",
            "int",
            "interface",
            "long",
            "native",
            "new",
            "null",
            "package",
            "private",
            "protected",
            "public",
            "return",
            "short",
            "static",
            "strictfp",
            "super",
            "switch",
            "synchronized",
            "this",
            "throw",
            "throws",
            "transient",
            "true",
            "try",
            "void",
            "volatile",
            "while",
            "_",
            "clone",
            "finalize",
            "getClass",
            "hashCode",
            "notify",
            "notifyAll",
            "toString",
            "wait");

    private final JsonNode document;
    private final Map<String, String> records = new LinkedHashMap<>(); // schema name -> record name
    private final Set<String> reflected = new TreeSet<>();

    private ModelGenerator(JsonNode document) {
        this.document = document;
    }

    /** The generated Java sources, by file name. */
    record Output(Map<String, String> sources, String reflectConfig) {}

    static Output generate(JsonNode document) {
        return new ModelGenerator(document).run();
    }

    private Output run() {
        JsonNode schemas = document.get("components").get("schemas");
        Set<String> taken = new TreeSet<>();
        for (Map.Entry<String, JsonNode> schema : schemas.properties()) {
            if (schema.getKey().endsWith("_Body") || !isObjectWithProperties(schema.getValue())) {
                continue;
            }
            String name = pascal(schema.getKey().replaceFirst("^Api_", ""));
            if (!taken.add(name)) {
                throw new IllegalStateException("two schemas map to the record " + name);
            }
            records.put(schema.getKey(), name);
        }

        Map<String, String> sources = new TreeMap<>();
        records.forEach((schema, name) -> {
            Imports imports = new Imports();
            String body = record(name, name, schemas.get(schema), imports, "");
            sources.put(name + ".java", HEADER + "package " + PACKAGE + ";\n\n" + imports + body);
        });
        sources.put(
                "package-info.java",
                HEADER + "/** Typed models of the built-in resource types and API bodies. */\npackage " + PACKAGE
                        + ";\n");
        return new Output(sources, reflectConfig());
    }

    /**
     * One record declaration.
     *
     * @param binaryName the class name below the package, {@code Outer$Inner} for a nested record
     */
    private String record(String name, String binaryName, JsonNode schema, Imports imports, String indent) {
        reflected.add(PACKAGE + "." + binaryName);
        List<String> components = new ArrayList<>();
        StringBuilder nested = new StringBuilder();
        String inner = indent + "    ";
        for (Map.Entry<String, JsonNode> property : schema.get("properties").properties()) {
            String json = property.getKey();
            String java = identifier(json);
            String annotation = "";
            if (!java.equals(json)) {
                annotation = "@" + imports.add("com.fasterxml.jackson.annotation.JsonProperty") + "(\"" + escape(json)
                        + "\") ";
            }
            String type = type(property.getValue(), json, binaryName, imports, nested, inner, 0);
            components.add(annotation + type + " " + java);
        }
        boolean extras = schema.get("properties").has("labels"); // resources and their inputs have body fields
        if (extras) {
            if (schema.get("properties").has(EXTRAS)) {
                throw new IllegalStateException(name + ": a field is called " + EXTRAS);
            }
            components.add("@" + imports.add("com.fasterxml.jackson.annotation.JsonAnySetter") + " @"
                    + imports.add("com.fasterxml.jackson.annotation.JsonAnyGetter") + " "
                    + imports.add("java.util.Map") + "<String, Object> " + EXTRAS);
        }

        StringBuilder out = new StringBuilder();
        String description = schema.path("description").isString()
                ? schema.get("description").stringValue()
                : null;
        if (description != null) {
            out.append(indent).append("/** ").append(javadoc(description)).append(" */\n");
        }
        String include = imports.add("com.fasterxml.jackson.annotation.JsonInclude");
        out.append(indent)
                .append('@')
                .append(include)
                .append('(')
                .append(include)
                .append(".Include.NON_NULL)\n");
        out.append(indent).append("public record ").append(name).append("(\n");
        out.append(inner).append("    ").append(String.join(",\n" + inner + "    ", components));
        out.append(") {\n");
        if (extras) {
            out.append('\n').append(inner).append("public ").append(name).append(" {\n");
            out.append(inner)
                    .append("    ")
                    .append(EXTRAS)
                    .append(" = ")
                    .append(EXTRAS)
                    .append(" == null\n");
            out.append(inner)
                    .append("            ? ")
                    .append(imports.add("java.util.Map"))
                    .append(".of()\n");
            out.append(inner).append("            : ").append(imports.add("java.util.Collections"));
            out.append(".unmodifiableMap(new ").append(imports.add("java.util.LinkedHashMap"));
            out.append("<>(").append(EXTRAS).append("));\n");
            out.append(inner).append("}\n");
        }
        out.append(nested);
        out.append(indent).append("}\n");
        return out.toString();
    }

    /** The Java type of a property. Anything the generator does not understand is an {@code Object}. */
    private String type(
            JsonNode schema,
            String property,
            String owner,
            Imports imports,
            StringBuilder nested,
            String indent,
            int depth) {
        if (depth > 8) {
            return "Object"; // a recursive $defs
        }
        JsonNode ref = schema.get("$ref");
        if (ref != null) {
            String target = ref.stringValue();
            if (target.startsWith(SCHEMAS) && records.containsKey(target.substring(SCHEMAS.length()))) {
                return records.get(target.substring(SCHEMAS.length()));
            }
            JsonNode resolved = target.startsWith("#/") ? document.at(target.substring(1)) : null;
            return resolved == null || resolved.isMissingNode()
                    ? "Object"
                    : type(resolved, property, owner, imports, nested, indent, depth + 1);
        }
        String format = schema.path("format").isString() ? schema.get("format").stringValue() : "";
        return switch (jsonType(schema)) {
            case "string" ->
                switch (format) {
                    case "date-time" -> imports.add("java.time.Instant");
                    case "date" -> imports.add("java.time.LocalDate");
                    default -> "String";
                };
            case "integer" -> format.equals("int64") ? "Long" : "Integer";
            case "number" -> "Double";
            case "boolean" -> "Boolean";
            case "array" ->
                imports.add("java.util.List") + "<"
                        + (schema.has("items")
                                ? type(
                                        schema.get("items"),
                                        property + "Item",
                                        owner,
                                        imports,
                                        nested,
                                        indent,
                                        depth + 1)
                                : "Object")
                        + ">";
            case "object" -> {
                if (isObjectWithProperties(schema)) {
                    String name = pascal(property);
                    name = property.endsWith("Item") ? name : name + "Object";
                    nested.append('\n').append(record(name, owner + "$" + name, schema, imports, indent));
                    yield name;
                }
                JsonNode values = schema.get("additionalProperties");
                String value = values != null && values.isObject()
                        ? type(values, property + "Item", owner, imports, nested, indent, depth + 1)
                        : "Object";
                yield imports.add("java.util.Map") + "<String, " + value + ">";
            }
            default -> "Object";
        };
    }

    /** The {@code type} keyword, ignoring {@code null}: every record component is nullable. Empty when unclear. */
    private static String jsonType(JsonNode schema) {
        JsonNode type = schema.path("type");
        if (type.isString()) {
            return type.stringValue();
        }
        List<String> names = new ArrayList<>();
        type.forEach(name -> names.add(name.stringValue()));
        names.remove("null");
        return names.size() == 1 ? names.getFirst() : "";
    }

    private static boolean isObjectWithProperties(JsonNode schema) {
        return jsonType(schema).equals("object")
                && schema.path("properties").isObject()
                && !schema.get("properties").isEmpty();
    }

    private String reflectConfig() {
        StringBuilder out = new StringBuilder("[\n");
        String separator = "";
        for (String name : reflected) {
            out.append(separator)
                    .append("  {\"name\": \"")
                    .append(name)
                    .append("\", \"allDeclaredConstructors\": true, \"allDeclaredMethods\": true,")
                    .append(" \"allDeclaredFields\": true}");
            separator = ",\n";
        }
        return out.append("\n]\n").toString();
    }

    private static String pascal(String name) {
        StringBuilder out = new StringBuilder();
        for (String word : name.split("[^A-Za-z0-9]+")) {
            if (!word.isEmpty()) {
                out.append(word.substring(0, 1).toUpperCase(Locale.ROOT)).append(word.substring(1));
            }
        }
        return out.toString();
    }

    private static String identifier(String json) {
        if (json.equals("continue")) {
            return "continueToken";
        }
        String pascal = pascal(json);
        String name = pascal.isEmpty() || Character.isDigit(pascal.charAt(0))
                ? "field" + pascal
                : pascal.substring(0, 1).toLowerCase(Locale.ROOT) + pascal.substring(1);
        if (json.matches("[a-z_$][A-Za-z0-9_$]*")) {
            name = json;
        }
        return RESERVED.contains(name) ? name + "Value" : name;
    }

    private static String escape(String text) {
        return text.replace("\\", "\\\\").replace("\"", "\\\"");
    }

    private static String javadoc(String text) {
        return text.replace("&", "&amp;")
                .replace("<", "&lt;")
                .replace("*/", "*&#47;")
                .replace("@", "&#64;")
                .replace("\\u", "&#92;u")
                .replace('\n', ' ');
    }

    /** The imports of one file; nested records add to the same ones. */
    private static final class Imports {
        private final Set<String> names = new TreeSet<>();

        String add(String name) {
            names.add(name);
            return name.substring(name.lastIndexOf('.') + 1);
        }

        @Override
        public String toString() {
            StringBuilder out = new StringBuilder();
            names.forEach(name -> out.append("import ").append(name).append(";\n"));
            return out.append('\n').toString();
        }
    }
}
