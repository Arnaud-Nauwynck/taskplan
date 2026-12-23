package org.taskplan.server.openapi;

import static org.assertj.core.api.Assertions.assertThat;

import com.networknt.schema.SchemaLocation;
import com.networknt.schema.SchemaRegistry;
import com.networknt.schema.SpecificationVersion;
import com.networknt.schema.dialect.DialectId;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Checks a document as an OpenAPI 3.1 validator does: the official document schema, the JSON Schema meta-schema for every
 * schema component, and the rules a schema cannot express (references resolve, operation ids are unique, path parameters
 * are declared).
 */
public final class OpenApiAssert {

    private static final Pattern PATH_PARAMETER = Pattern.compile("\\{([^}]+)}");
    private static final List<String> METHODS = List.of("get", "put", "post", "delete", "patch");

    private OpenApiAssert() {}

    public static void assertValid(JsonNode document) throws IOException {
        SchemaRegistry registry = SchemaRegistry.withDefaultDialect(SpecificationVersion.DRAFT_2020_12);
        try (InputStream in = OpenApiAssert.class.getResourceAsStream("/openapi/oas-3.1-schema-2022-10-07.json")) {
            JsonNode official = JsonMapper.shared().readTree(in);
            assertThat(registry.getSchema(official).validate(document)).isEmpty();
        }
        for (Map.Entry<String, JsonNode> schema :
                document.at("/components/schemas").properties()) {
            assertThat(registry.getSchema(SchemaLocation.of(DialectId.DRAFT_2020_12))
                            .validate(schema.getValue()))
                    .as(schema.getKey())
                    .isEmpty();
        }
        assertReferencesResolve(document, document);
        assertThat(operationIds(document)).doesNotHaveDuplicates();
        for (Map.Entry<String, JsonNode> path : document.get("paths").properties()) {
            List<String> declared = new ArrayList<>();
            for (JsonNode parameter : path.getValue().path("parameters")) {
                JsonNode resolved =
                        document.at(parameter.get("$ref").stringValue().substring(1));
                declared.add(resolved.get("name").stringValue());
            }
            List<String> used = new ArrayList<>();
            Matcher matcher = PATH_PARAMETER.matcher(path.getKey());
            while (matcher.find()) {
                used.add(matcher.group(1));
            }
            assertThat(declared).as(path.getKey()).isEqualTo(used);
        }
    }

    public static List<String> operationIds(JsonNode document) {
        List<String> ids = new ArrayList<>();
        for (JsonNode path : document.get("paths")) {
            for (String method : METHODS) {
                if (path.has(method)) {
                    ids.add(path.get(method).get("operationId").stringValue());
                }
            }
        }
        return ids;
    }

    /** Every local reference points somewhere, except inside a schema with its own {@code $id}. */
    private static void assertReferencesResolve(JsonNode document, JsonNode node) {
        if (node.isObject() && node.has("$id")) {
            return;
        }
        if (node.isObject()
                && node.has("$ref")
                && node.get("$ref").isString()
                && node.get("$ref").stringValue().startsWith("#")) {
            String ref = node.get("$ref").stringValue();
            assertThat(document.at(ref.substring(1)).isMissingNode()).as(ref).isFalse();
        }
        node.forEach(child -> assertReferencesResolve(document, child));
    }
}
