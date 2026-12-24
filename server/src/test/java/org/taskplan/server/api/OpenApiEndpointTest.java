package org.taskplan.server.api;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.net.http.HttpResponse;
import java.util.Set;
import java.util.TreeSet;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;
import org.taskplan.server.openapi.OpenApiAssert;
import tools.jackson.databind.JsonNode;

@SpringBootTest(webEnvironment = WebEnvironment.RANDOM_PORT)
class OpenApiEndpointTest extends HttpApiTest {

    private static final String PATH = "/api/v1/openapi.json";

    @Autowired
    RequestMappingHandlerMapping requestMappingHandlerMapping;

    private JsonNode document() throws IOException, InterruptedException {
        HttpResponse<String> response = send("GET", PATH, null, null, null);
        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.headers().firstValue("Content-Type").orElse("")).startsWith("application/json");
        return JSON.readTree(response.body());
    }

    @Test
    void theDocumentIsValidOpenApi31() throws Exception {
        JsonNode document = document();
        OpenApiAssert.assertValid(document);
        assertThat(OpenApiAssert.operationIds(document))
                .contains("createTask", "listTasks", "getTask", "replaceTask", "patchTask", "deleteTask", "createType");
    }

    @Test
    void theDocumentFollowsTheTypeRegistry() throws Exception {
        String etag =
                send("GET", PATH, null, null, null).headers().firstValue("ETag").orElseThrow();
        assertThat(sendWithHeader("GET", PATH, null, "If-None-Match", etag, null)
                        .statusCode())
                .isEqualTo(304);

        ensureType("{\"id\":\"oa-item\",\"idStrategy\":\"name\",\"scope\":\"plan\","
                + "\"schema\":{\"type\":\"object\",\"properties\":{\"size\":{\"type\":\"integer\"}}}}");
        assertThat(sendWithHeader("GET", PATH, null, "If-None-Match", etag, null)
                        .statusCode())
                .isEqualTo(200);
        JsonNode added = document();
        OpenApiAssert.assertValid(added);
        assertThat(OpenApiAssert.operationIds(added)).contains("createOaItem");
        assertThat(added.at("/components/schemas/OaItem/properties/size/type").stringValue())
                .isEqualTo("integer");

        assertThat(send("DELETE", "/api/v1/plans/root/type/oa-item", null, null, null)
                        .statusCode())
                .isEqualTo(200);
        assertThat(OpenApiAssert.operationIds(document())).doesNotContain("createOaItem");
    }

    /** Fails when an endpoint is added, removed or renamed without the generator following. */
    @Test
    void theDocumentListsExactlyTheServedEndpoints() throws Exception {
        Set<String> served = new TreeSet<>();
        requestMappingHandlerMapping.getHandlerMethods().forEach((mapping, handler) -> {
            if (!handler.getBeanType().getPackageName().startsWith("org.taskplan")) {
                return;
            }
            for (String pattern : mapping.getPatternValues()) {
                for (RequestMethod method : mapping.getMethodsCondition().getMethods()) {
                    if (pattern.startsWith("/api/v1")) {
                        String path = pattern.substring("/api/v1".length());
                        // type routes under a plan are documented per type; the every-plan list is one generic path
                        served.add(method + " " + (path.startsWith("/plans/") ? path.replace("{type}", "task") : path));
                    }
                }
            }
        });
        Set<String> documented = new TreeSet<>();
        document().get("paths").properties().forEach(path -> {
            for (String method : path.getValue().propertyNames()) {
                String key = path.getKey();
                // the fixed plan paths that are not generic type paths: the task endpoints and the graph
                boolean taskPath = key.equals("/plans/{plan}/task")
                        || key.startsWith("/plans/{plan}/task/")
                        || key.equals("/plans/{plan}/graph");
                boolean contentPath = key.startsWith("/plans/{plan}/artifact/uploads")
                        || key.equals("/plans/{plan}/artifact/{id}/content");
                boolean otherType = key.matches("/plans/[^/]+/.*") && !taskPath && !contentPath;
                if (!method.equals("parameters") && !otherType) {
                    documented.add(method.toUpperCase(java.util.Locale.ROOT) + " " + path.getKey());
                }
            }
        });
        assertThat(documented).isEqualTo(served);
    }
}
