package org.taskplan.server.api;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse;
import java.net.http.HttpResponse.BodyHandlers;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.taskplan.server.TestDataDir;
import tools.jackson.databind.json.JsonMapper;

/** Shared HTTP plumbing for API tests running against a random port. */
abstract class HttpApiTest {

    @DynamicPropertySource
    static void dataDir(DynamicPropertyRegistry registry) {
        TestDataDir.register(registry);
    }

    static final JsonMapper JSON = JsonMapper.builder().build();
    static final String JSON_TYPE = "application/json";
    static final String PATCH_TYPE = "application/merge-patch+json";

    @LocalServerPort
    int port;

    private final HttpClient client = HttpClient.newHttpClient();

    HttpResponse<String> send(String method, String path, String contentType, String ifMatch, String body)
            throws IOException, InterruptedException {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                .method(method, body == null ? BodyPublishers.noBody() : BodyPublishers.ofString(body))
                .header("Authorization", "Bearer " + TestDataDir.ADMIN_TOKEN);
        if (contentType != null) {
            request.header("Content-Type", contentType);
        }
        if (ifMatch != null) {
            request.header("If-Match", ifMatch);
        }
        return client.send(request.build(), BodyHandlers.ofString());
    }

    /** Like {@link #send(String, String, String, String, String)} with one extra request header. */
    HttpResponse<String> sendWithHeader(
            String method, String path, String contentType, String name, String value, String body)
            throws IOException, InterruptedException {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                .method(method, body == null ? BodyPublishers.noBody() : BodyPublishers.ofString(body))
                .header("Authorization", "Bearer " + TestDataDir.ADMIN_TOKEN)
                .header(name, value);
        if (contentType != null) {
            request.header("Content-Type", contentType);
        }
        return client.send(request.build(), BodyHandlers.ofString());
    }

    /** Creates the plan unless it already exists (contexts are shared between tests). */
    void ensurePlan(String plan) throws IOException, InterruptedException {
        HttpResponse<String> response = send("POST", "/api/v1/plans", JSON_TYPE, null, "{\"id\":\"" + plan + "\"}");
        assertThat(response.statusCode()).isIn(201, 409);
    }

    /** Registers a type in the root plan unless it already exists (contexts are shared between tests). */
    void ensureType(String definition) throws IOException, InterruptedException {
        HttpResponse<String> response = send("POST", "/api/v1/plans/root/type", JSON_TYPE, null, definition);
        assertThat(response.statusCode()).isIn(201, 409);
    }

    /** Creates a day-id resource and returns its id. */
    String createDay(String plan, String type, String json) throws IOException, InterruptedException {
        HttpResponse<String> created = send("POST", "/api/v1/plans/" + plan + "/" + type, JSON_TYPE, null, json);
        assertThat(created.statusCode()).isEqualTo(201);
        return JSON.readTree(created.body()).get("id").stringValue();
    }

    static String problemCode(HttpResponse<String> response) {
        return JSON.readTree(response.body()).get("code").stringValue();
    }
}
