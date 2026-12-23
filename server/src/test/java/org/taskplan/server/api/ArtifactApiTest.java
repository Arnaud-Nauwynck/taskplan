package org.taskplan.server.api;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.net.http.HttpResponse;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import tools.jackson.databind.JsonNode;

/** The built-in artifact type (PRD.md, Built-in type: artifact): inline content, server size and digest, immutable. */
@SpringBootTest(webEnvironment = WebEnvironment.RANDOM_PORT)
class ArtifactApiTest extends HttpApiTest {

    private static final String PLAN = "artifacts";
    private static final String ARTIFACTS = "/api/v1/plans/" + PLAN + "/artifact";

    @BeforeEach
    void setUp() throws IOException, InterruptedException {
        ensurePlan(PLAN);
    }

    private static String body(String content, String extra) {
        return "{\"task\":\"2026-12-22:1\",\"kind\":\"diff\",\"contentType\":\"text/x-diff\",\"content\":\"" + content
                + "\"" + extra + "}";
    }

    private HttpResponse<String> create(String body) throws IOException, InterruptedException {
        return send("POST", ARTIFACTS, JSON_TYPE, null, body);
    }

    @Test
    void serverSetsSizeAndDigestOfTheDecodedContent() throws IOException, InterruptedException {
        // "abc" in base64
        HttpResponse<String> created = create(body("YWJj", ",\"contentEncoding\":\"base64\",\"size\":99"));

        assertThat(created.statusCode()).isEqualTo(201);
        JsonNode artifact = JSON.readTree(created.body());
        assertThat(artifact.get("size").intValue()).isEqualTo(3);
        assertThat(artifact.get("sha256").stringValue())
                .isEqualTo("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad");
    }

    @Test
    void contentOverTheInlineCapOrOfAnArtifactWithoutOwnerIsRejected() throws IOException, InterruptedException {
        assertThat(create(body("x".repeat(256 * 1024 + 1), "")).statusCode()).isEqualTo(422);
        assertThat(create("{\"kind\":\"diff\",\"contentType\":\"text/x-diff\",\"content\":\"a\"}")
                        .statusCode())
                .isEqualTo(422);
    }

    @Test
    void artifactsAreImmutable() throws IOException, InterruptedException {
        String id = JSON.readTree(create(body("one", "")).body()).get("id").stringValue();

        HttpResponse<String> patched =
                send("PATCH", ARTIFACTS + "/" + id, "application/merge-patch+json", null, "{\"content\":\"two\"}");

        assertThat(patched.statusCode()).isEqualTo(409);
    }
}
