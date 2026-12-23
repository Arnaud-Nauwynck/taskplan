package org.taskplan.server.api;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.net.http.HttpResponse;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;

/**
 * The type registry over REST (PRD.md, Built-in type: type): types registered at runtime are served at once, unknown
 * types are 404, built-in and in-use types are refused on delete, and the lifecycle rules hold.
 *
 * <p>The Spring context and its store are shared with the other API tests, so every test uses its own type names.
 */
@SpringBootTest(webEnvironment = WebEnvironment.RANDOM_PORT)
class TypeRegistryTest extends HttpApiTest {

    private static final String ROOT_TYPES = "/api/v1/plans/root/type";

    @Test
    void typeRegisteredAtRuntimeIsServedWithoutRestart() throws IOException, InterruptedException {
        ensurePlan("reg-a");
        HttpResponse<String> registered = send(
                "POST",
                ROOT_TYPES,
                JSON_TYPE,
                null,
                "{\"id\":\"reg-widget\",\"idStrategy\":\"day\",\"scope\":\"plan\"}");
        assertThat(registered.statusCode()).isEqualTo(201);

        String id = createDay("reg-a", "reg-widget", "{\"title\":\"first\"}");
        assertThat(id).matches("\\d{4}-\\d{2}-\\d{2}:\\d+");
        HttpResponse<String> list = send("GET", "/api/v1/plans/reg-a/reg-widget", null, null, null);
        assertThat(list.statusCode()).isEqualTo(200);
        assertThat(JSON.readTree(list.body()).get("items")).hasSize(1);
    }

    @Test
    void unknownTypeIsNotFound() throws IOException, InterruptedException {
        ensurePlan("reg-b");
        HttpResponse<String> response = send("GET", "/api/v1/plans/reg-b/reg-never-registered", null, null, null);
        assertThat(response.statusCode()).isEqualTo(404);
        assertThat(problemCode(response)).isEqualTo("unknown_type");
        assertThat(send("POST", "/api/v1/plans/reg-b/reg-never-registered", JSON_TYPE, null, "{}")
                        .statusCode())
                .isEqualTo(404);
    }

    @Test
    void builtinTypeCannotBeDeleted() throws IOException, InterruptedException {
        HttpResponse<String> deleted = send("DELETE", ROOT_TYPES + "/task", null, null, null);
        assertThat(deleted.statusCode()).isEqualTo(409);
        assertThat(problemCode(deleted)).isEqualTo("builtin_type");
        assertThat(send("GET", ROOT_TYPES + "/task", null, null, null).statusCode())
                .isEqualTo(200);
    }

    @Test
    void typeWithResourcesCannotBeDeletedUntilTheyAreGone() throws IOException, InterruptedException {
        ensurePlan("reg-c");
        send("POST", ROOT_TYPES, JSON_TYPE, null, "{\"id\":\"reg-gadget\",\"idStrategy\":\"day\",\"scope\":\"plan\"}");
        String id = createDay("reg-c", "reg-gadget", "{}");

        HttpResponse<String> refused = send("DELETE", ROOT_TYPES + "/reg-gadget", null, null, null);
        assertThat(refused.statusCode()).isEqualTo(409);
        assertThat(problemCode(refused)).isEqualTo("type_in_use");

        assertThat(send("DELETE", "/api/v1/plans/reg-c/reg-gadget/" + id, null, null, null)
                        .statusCode())
                .isEqualTo(200);
        assertThat(send("DELETE", ROOT_TYPES + "/reg-gadget", null, null, null).statusCode())
                .isEqualTo(200);
        HttpResponse<String> gone = send("POST", "/api/v1/plans/reg-c/reg-gadget", JSON_TYPE, null, "{}");
        assertThat(problemCode(gone)).isEqualTo("unknown_type");
    }

    @Test
    void invalidDefinitionsAreUnprocessable() throws IOException, InterruptedException {
        assertInvalid("{\"id\":\"Bad.Name\",\"idStrategy\":\"day\",\"scope\":\"plan\"}", "invalid_type");
        assertInvalid("{\"id\":\"reg-x1\",\"idStrategy\":\"weird\",\"scope\":\"plan\"}", "invalid_type");
        assertInvalid("{\"id\":\"reg-x2\",\"idStrategy\":\"day\"}", "invalid_type");
        assertInvalid("{\"id\":\"reg-x3\",\"idStrategy\":\"day\",\"scope\":\"plan\",\"builtin\":true}", "invalid_type");
        // 'plan' is reserved: plans are stored outside the registry
        assertInvalid("{\"id\":\"plan\",\"idStrategy\":\"name\",\"scope\":\"root\"}", "invalid_type");
        assertInvalid(
                "{\"id\":\"reg-x4\",\"idStrategy\":\"day\",\"scope\":\"plan\",\"references\":"
                        + "[{\"field\":\"owner\",\"targetType\":\"reg-nope\",\"many\":false}]}",
                "invalid_reference");
        assertInvalid(
                "{\"id\":\"reg-x5\",\"idStrategy\":\"day\",\"scope\":\"plan\","
                        + "\"schema\":{\"properties\":{\"a\":{\"type\":\"string\"}}},\"indexedFields\":[\"b\"]}",
                "invalid_type");
    }

    @Test
    void rootScopedTypeLivesOnlyInTheRootPlan() throws IOException, InterruptedException {
        ensurePlan("reg-d");
        assertThat(send(
                                "POST",
                                ROOT_TYPES,
                                JSON_TYPE,
                                null,
                                "{\"id\":\"reg-global\",\"idStrategy\":\"name\",\"scope\":\"root\"}")
                        .statusCode())
                .isEqualTo(201);
        HttpResponse<String> inPlan =
                send("POST", "/api/v1/plans/reg-d/reg-global", JSON_TYPE, null, "{\"id\":\"g-1\"}");
        assertThat(inPlan.statusCode()).isEqualTo(400);
        HttpResponse<String> inRoot =
                send("POST", "/api/v1/plans/root/reg-global", JSON_TYPE, null, "{\"id\":\"g-1\"}");
        assertThat(inRoot.statusCode()).isEqualTo(201);
    }

    @Test
    void idStrategyAndScopeAreImmutable() throws IOException, InterruptedException {
        send("POST", ROOT_TYPES, JSON_TYPE, null, "{\"id\":\"reg-fixed\",\"idStrategy\":\"day\",\"scope\":\"plan\"}");
        HttpResponse<String> current = send("GET", ROOT_TYPES + "/reg-fixed", null, null, null);
        String etag = current.headers().firstValue("ETag").orElseThrow();
        HttpResponse<String> changed =
                send("PUT", ROOT_TYPES + "/reg-fixed", JSON_TYPE, etag, "{\"idStrategy\":\"name\",\"scope\":\"plan\"}");
        assertThat(changed.statusCode()).isEqualTo(422);
        assertThat(problemCode(changed)).isEqualTo("invalid_type");
    }

    @Test
    void schemaChangesAreAdditiveOnly() throws IOException, InterruptedException {
        send(
                "POST",
                ROOT_TYPES,
                JSON_TYPE,
                null,
                "{\"id\":\"reg-doc\",\"idStrategy\":\"day\",\"scope\":\"plan\",\"schema\":{"
                        + "\"properties\":{\"title\":{\"type\":\"string\"}},\"required\":[\"title\"]}}");
        String path = ROOT_TYPES + "/reg-doc";
        String etag =
                send("GET", path, null, null, null).headers().firstValue("ETag").orElseThrow();

        HttpResponse<String> added = send(
                "PUT",
                path,
                JSON_TYPE,
                etag,
                "{\"idStrategy\":\"day\",\"scope\":\"plan\",\"schema\":{\"properties\":{"
                        + "\"title\":{\"type\":\"string\"},\"note\":{\"type\":\"string\"}},\"required\":[\"title\"]}}");
        assertThat(added.statusCode()).isEqualTo(200);
        String newEtag = added.headers().firstValue("ETag").orElseThrow();

        HttpResponse<String> removed = send(
                "PUT",
                path,
                JSON_TYPE,
                newEtag,
                "{\"idStrategy\":\"day\",\"scope\":\"plan\",\"schema\":{\"properties\":{"
                        + "\"note\":{\"type\":\"string\"}}}}");
        assertThat(removed.statusCode()).isEqualTo(422);
        assertThat(problemCode(removed)).isEqualTo("invalid_type");

        HttpResponse<String> required = send(
                "PUT",
                path,
                JSON_TYPE,
                newEtag,
                "{\"idStrategy\":\"day\",\"scope\":\"plan\",\"schema\":{\"properties\":{"
                        + "\"title\":{\"type\":\"string\"},\"note\":{\"type\":\"string\"}},"
                        + "\"required\":[\"title\",\"note\"]}}");
        assertThat(required.statusCode()).isEqualTo(422);
    }

    private void assertInvalid(String definition, String code) throws IOException, InterruptedException {
        HttpResponse<String> response = send("POST", ROOT_TYPES, JSON_TYPE, null, definition);
        assertThat(response.statusCode()).isEqualTo(422);
        assertThat(problemCode(response)).isEqualTo(code);
    }
}
