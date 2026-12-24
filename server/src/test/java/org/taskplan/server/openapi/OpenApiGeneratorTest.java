package org.taskplan.server.openapi;

import static org.assertj.core.api.Assertions.assertThat;

import com.networknt.schema.SchemaRegistry;
import com.networknt.schema.SpecificationVersion;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.taskplan.server.core.TypeDefinition;
import org.taskplan.server.core.TypeDefinition.IdStrategy;
import org.taskplan.server.core.TypeDefinition.Scope;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

class OpenApiGeneratorTest {

    private static final JsonMapper JSON = JsonMapper.shared();

    private static TypeDefinition type(String name, IdStrategy ids, Scope scope, String schema, String... indexed) {
        return new TypeDefinition(
                name,
                ids,
                null,
                scope,
                schema == null ? null : (ObjectNode) JSON.readTree(schema),
                Arrays.asList(indexed),
                List.of(),
                List.of(),
                List.of(),
                false);
    }

    private static JsonNode schema(JsonNode document, String name) {
        return document.at("/components/schemas/" + name);
    }

    /** Validates an instance against a component, with the whole document in scope for its references. */
    private static boolean accepts(JsonNode document, String component, String instance) {
        ObjectNode root = JSON.createObjectNode().put("$ref", "#/components/schemas/" + component);
        root.set("components", document.get("components"));
        return SchemaRegistry.withDefaultDialect(SpecificationVersion.DRAFT_2020_12)
                .getSchema(root)
                .validate(JSON.readTree(instance))
                .isEmpty();
    }

    @Test
    void operationIdsFollowTheTypeName() throws Exception {
        JsonNode document = OpenApiGenerator.generate(List.of(type("my-item", IdStrategy.DAY, Scope.PLAN, null)));
        OpenApiAssert.assertValid(document);
        assertThat(OpenApiAssert.operationIds(document))
                .containsExactlyInAnyOrder(
                        "serverInfo",
                        "whoami",
                        "oidcClient",
                        "openapiDocument",
                        "listAudit",
                        "adminSnapshot",
                        "startArtifactUpload",
                        "appendArtifactUpload",
                        "getArtifactContent",
                        "issueToken",
                        "jwksDocument",
                        "listPlans",
                        "createPlan",
                        "getPlan",
                        "replacePlan",
                        "patchPlan",
                        "deletePlan",
                        "getTaskContext",
                        "getGraph",
                        "listEveryPlan",
                        "watchTypes",
                        "createMyItem",
                        "listMyItems",
                        "getMyItem",
                        "replaceMyItem",
                        "patchMyItem",
                        "deleteMyItem");
        assertThat(document.at("/paths/~1plans~1{plan}~1my-item~1{id}/patch/operationId")
                        .stringValue())
                .isEqualTo("patchMyItem");
    }

    @Test
    void similarTypeNamesNeverCollide() throws Exception {
        List<String> names = List.of(
                "a",
                "a-",
                "a--b",
                "a--body",
                "a-1",
                "a-b",
                "a1",
                "ab",
                "api",
                "api-problem",
                "body",
                "info",
                "item",
                "item-body",
                "item-list",
                "items",
                "problem",
                "server-info");
        Set<String> pascal = names.stream().map(OpenApiGenerator::pascal).collect(Collectors.toSet());
        assertThat(pascal).hasSameSizeAs(names).contains("A__1", "A1", "AB", "Ab");

        JsonNode document = OpenApiGenerator.generate(names.stream()
                .map(name -> type(name, IdStrategy.NAME, Scope.PLAN, null))
                .toList());
        OpenApiAssert.assertValid(document);
        // Each type adds the same number of schemas, so none overwrote another.
        int shared =
                OpenApiGenerator.generate(List.of()).at("/components/schemas").size();
        int each = OpenApiGenerator.generate(List.of(type("x", IdStrategy.NAME, Scope.PLAN, null)))
                        .at("/components/schemas")
                        .size()
                - shared;
        assertThat(document.at("/components/schemas").size()).isEqualTo(shared + each * names.size());
    }

    @Test
    void aStrictBodySchemaStillAcceptsTheEnvelope() throws Exception {
        String schema = """
                {"$schema":"https://json-schema.org/draft/2020-12/schema","type":"object","additionalProperties":false,
                 "required":["title"],
                 "properties":{"title":{"type":"string"},"child":{"$ref":"#/$defs/node"},
                               "raw":{"const":{"$ref":"#/kept"}}},
                 "$defs":{"node":{"type":"object","properties":{"next":{"$ref":"#/$defs/node"},"size":{"type":"integer"}}}}}
                """;
        JsonNode document =
                OpenApiGenerator.generate(List.of(type("strict", IdStrategy.NAME, Scope.PLAN, schema, "title")));
        assertThat(schema(document, "Strict_Body").at("/properties/child/$ref").stringValue())
                .isEqualTo("#/components/schemas/Strict_Body/$defs/node");
        assertThat(schema(document, "Strict_Body")
                        .at("/properties/raw/const/$ref")
                        .stringValue())
                .isEqualTo("#/kept");

        String stored = "\"type\":\"strict\",\"plan\":\"p\",\"id\":\"x\",\"version\":3,"
                + "\"createdTime\":\"2026-12-22T00:00:00Z\",\"updatedTime\":\"2026-12-22T00:00:00Z\","
                + "\"createdBy\":\"a\",\"updatedBy\":\"a\"";
        assertThat(accepts(document, "Strict", "{" + stored + ",\"title\":\"t\",\"child\":{\"next\":{\"size\":1}}}"))
                .isTrue();
        assertThat(accepts(
                        document, "Strict", "{" + stored + ",\"title\":\"t\",\"child\":{\"next\":{\"size\":\"1\"}}}"))
                .isFalse();
        assertThat(accepts(document, "Strict", "{" + stored + ",\"title\":\"t\",\"other\":1}"))
                .isFalse();
        assertThat(accepts(document, "Strict_Create", "{\"id\":\"x\",\"title\":\"t\",\"labels\":{\"a\":\"b\"}}"))
                .isTrue();
        assertThat(accepts(document, "Strict_Create", "{\"title\":\"t\"}")).isFalse();
        assertThat(accepts(document, "Strict_Replace", "{\"version\":3,\"title\":\"t\"}"))
                .isTrue();
    }

    @Test
    void aSchemaWithAnchorsKeepsItsOwnScope() throws Exception {
        String schema = "{\"type\":\"object\",\"properties\":{\"n\":{\"$ref\":\"#num\"}},"
                + "\"$defs\":{\"n\":{\"$anchor\":\"num\",\"type\":\"integer\"}}}";
        JsonNode document = OpenApiGenerator.generate(List.of(
                type("one", IdStrategy.DAY, Scope.PLAN, schema), type("two", IdStrategy.DAY, Scope.PLAN, schema)));
        OpenApiAssert.assertValid(document);
        assertThat(schema(document, "One_Body").get("$id").stringValue()).isEqualTo("urn:taskplan:type:one");
        assertThat(schema(document, "Two_Body").at("/properties/n/$ref").stringValue())
                .isEqualTo("#num");
    }

    @Test
    void rootTypesHaveNoPlanParameterAndListsNameTheirFields() {
        JsonNode document = OpenApiGenerator.generate(List.of(
                type("role", IdStrategy.NAME, Scope.ROOT, null),
                type("t", IdStrategy.DAY, Scope.PLAN, null, "tags[]")));
        assertThat(document.get("paths").propertyNames()).contains("/plans/root/role", "/plans/root/role/{id}");
        List<String> descriptions = Stream.of("fieldSelector", "sort")
                .map(name -> {
                    for (JsonNode parameter : document.at("/paths/~1plans~1{plan}~1t/get/parameters")) {
                        if (name.equals(parameter.path("name").asString(""))) {
                            return parameter.get("description").stringValue();
                        }
                    }
                    return "";
                })
                .toList();
        assertThat(descriptions.get(0)).contains("tags").contains("createdTime");
        assertThat(descriptions.get(1)).doesNotContain("tags").contains("createdTime");
    }
}
