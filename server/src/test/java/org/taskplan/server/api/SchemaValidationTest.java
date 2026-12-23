package org.taskplan.server.api;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.net.http.HttpResponse;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import tools.jackson.databind.JsonNode;

/** Body schemas of registered types are enforced on create, replace and merge-patch (taskplan-rxz.17). */
@SpringBootTest(webEnvironment = WebEnvironment.RANDOM_PORT)
class SchemaValidationTest extends HttpApiTest {

    private static final String TYPE = "/api/v1/plans/root/type";
    private static final String ITEMS = "/api/v1/plans/sv/sv-contact";

    @BeforeEach
    void register() throws IOException, InterruptedException {
        ensurePlan("sv");
        ensureType("{\"id\":\"sv-contact\",\"idStrategy\":\"day\",\"scope\":\"plan\",\"schema\":{"
                + "\"type\":\"object\","
                + "\"required\":[\"email\"],"
                + "\"properties\":{"
                + "\"email\":{\"type\":\"string\"},"
                + "\"age\":{\"type\":\"integer\",\"minimum\":0},"
                + "\"status\":{\"enum\":[\"open\",\"closed\"]}}}}");
    }

    @Test
    void validBodyIsAccepted() throws IOException, InterruptedException {
        HttpResponse<String> created =
                send("POST", ITEMS, JSON_TYPE, null, "{\"email\":\"a@b.c\",\"age\":3,\"status\":\"open\"}");
        assertThat(created.statusCode()).isEqualTo(201);
    }

    @Test
    void missingRequiredFieldIsRejectedWithAPointer() throws IOException, InterruptedException {
        HttpResponse<String> response = send("POST", ITEMS, JSON_TYPE, null, "{\"age\":3}");
        assertThat(response.statusCode()).isEqualTo(422);
        assertThat(problemCode(response)).isEqualTo("schema_violation");
        assertThat(errors(response)).isNotEmpty();
    }

    @Test
    void wrongTypeAndEnumViolationsNameTheirPointers() throws IOException, InterruptedException {
        HttpResponse<String> wrongType = send("POST", ITEMS, JSON_TYPE, null, "{\"email\":\"x\",\"age\":\"three\"}");
        assertThat(wrongType.statusCode()).isEqualTo(422);
        assertThat(errors(wrongType))
                .anyMatch(error -> error.get("pointer").stringValue().equals("/age"));

        HttpResponse<String> badEnum = send("POST", ITEMS, JSON_TYPE, null, "{\"email\":\"x\",\"status\":\"maybe\"}");
        assertThat(badEnum.statusCode()).isEqualTo(422);
        assertThat(errors(badEnum))
                .anyMatch(error -> error.get("pointer").stringValue().equals("/status"));
    }

    @Test
    void replaceIsValidatedToo() throws IOException, InterruptedException {
        String id = createOk("{\"email\":\"r@x.y\"}");
        String path = ITEMS + "/" + id;
        String etag =
                send("GET", path, null, null, null).headers().firstValue("ETag").orElseThrow();

        assertThat(send("PUT", path, JSON_TYPE, etag, "{\"age\":1}").statusCode())
                .isEqualTo(422);
        assertThat(send("PUT", path, JSON_TYPE, etag, "{\"email\":\"s@x.y\",\"age\":1}")
                        .statusCode())
                .isEqualTo(200);
    }

    @Test
    void mergePatchProducingAnInvalidDocumentIsRejected() throws IOException, InterruptedException {
        String id = createOk("{\"email\":\"p@x.y\",\"age\":5}");
        String path = ITEMS + "/" + id;

        HttpResponse<String> bad = send("PATCH", path, PATCH_TYPE, null, "{\"age\":-1}");
        assertThat(bad.statusCode()).isEqualTo(422);
        assertThat(problemCode(bad)).isEqualTo("schema_violation");

        HttpResponse<String> removed = send("PATCH", path, PATCH_TYPE, null, "{\"email\":null}");
        assertThat(removed.statusCode()).isEqualTo(422);

        HttpResponse<String> good = send("PATCH", path, PATCH_TYPE, null, "{\"age\":6}");
        assertThat(good.statusCode()).isEqualTo(200);
        assertThat(JSON.readTree(good.body()).get("age").intValue()).isEqualTo(6);
    }

    @Test
    void invalidSchemaIsRefusedAtRegistration() throws IOException, InterruptedException {
        HttpResponse<String> response = send(
                "POST",
                TYPE,
                JSON_TYPE,
                null,
                "{\"id\":\"sv-broken\",\"idStrategy\":\"day\",\"scope\":\"plan\",\"schema\":{\"type\":12}}");
        assertThat(response.statusCode()).isEqualTo(422);
        assertThat(problemCode(response)).isEqualTo("invalid_type");
    }

    private String createOk(String body) throws IOException, InterruptedException {
        HttpResponse<String> created = send("POST", ITEMS, JSON_TYPE, null, body);
        assertThat(created.statusCode()).isEqualTo(201);
        return JSON.readTree(created.body()).get("id").stringValue();
    }

    private static Iterable<JsonNode> errors(HttpResponse<String> response) {
        return JSON.readTree(response.body()).get("errors");
    }
}
