package org.taskplan.server.api;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import org.taskplan.server.TaskplanProperties;
import tools.jackson.databind.JsonNode;

/** The built-in artifact type (PRD.md, Built-in type: artifact): inline content, server size and digest, immutable. */
@SpringBootTest(webEnvironment = WebEnvironment.RANDOM_PORT)
class ArtifactApiTest extends HttpApiTest {

    private static final String PLAN = "artifacts";
    private static final String ARTIFACTS = "/api/v1/plans/" + PLAN + "/artifact";

    @Autowired
    TaskplanProperties properties;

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

    private HttpResponse<String> upload(String method, String path, String content)
            throws IOException, InterruptedException {
        return send(method, ARTIFACTS + "/uploads" + path, "application/octet-stream", null, content);
    }

    private static String referencing(String ref) {
        return "{\"task\":\"2026-12-22:1\",\"kind\":\"log\",\"contentType\":\"text/plain\",\"contentRef\":\"" + ref
                + "\"}";
    }

    @Test
    void contentOverTheInlineCapIsUploadedInPiecesAndDeletedWithItsArtifact() throws IOException, InterruptedException {
        String first = "x".repeat(300 * 1024);
        HttpResponse<String> started = upload("POST", "", first);
        assertThat(started.statusCode()).isEqualTo(201);
        String ref = JSON.readTree(started.body()).get("contentRef").stringValue();
        assertThat(upload("PUT", "/" + ref + "?offset=7", "tail").statusCode()).isEqualTo(409);
        assertThat(upload("PUT", "/" + ref + "?offset=" + first.length(), "tail")
                        .statusCode())
                .isEqualTo(200);

        HttpResponse<String> created = create(referencing(ref));

        assertThat(created.statusCode()).isEqualTo(201);
        JsonNode artifact = JSON.readTree(created.body());
        assertThat(artifact.get("size").intValue()).isEqualTo(first.length() + 4);
        assertThat(artifact.get("sha256").stringValue()).hasSize(64);
        assertThat(artifact.has("content")).isFalse();
        String item = ARTIFACTS + "/" + artifact.get("id").stringValue();
        assertThat(send("GET", item + "/content", null, null, null).body()).isEqualTo(first + "tail");
        // what an artifact names no longer grows
        assertThat(upload("PUT", "/" + ref + "?offset=" + (first.length() + 4), "more")
                        .statusCode())
                .isEqualTo(409);

        Path blob = properties.dataDir().resolve("artifacts").resolve(ref);
        assertThat(blob).exists();
        assertThat(send("DELETE", item, null, null, null).statusCode()).isEqualTo(200);
        long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        while (Files.exists(blob) && System.nanoTime() < deadline) {
            Thread.sleep(20);
        }
        assertThat(blob).doesNotExist();
    }

    @Test
    void theContentOfAnInlineArtifactIsItsDecodedBytes() throws IOException, InterruptedException {
        String id = JSON.readTree(
                        create(body("YWJj", ",\"contentEncoding\":\"base64\"")).body())
                .get("id")
                .stringValue();

        HttpResponse<String> content = send("GET", ARTIFACTS + "/" + id + "/content", null, null, null);

        assertThat(content.body()).isEqualTo("abc");
        assertThat(content.headers().firstValue("Content-Type")).hasValue("application/octet-stream");
    }

    @Test
    void anUnknownContentRefOrOneNextToContentIsRejected() throws IOException, InterruptedException {
        assertThat(create(referencing("blob-" + "0".repeat(32))).statusCode()).isEqualTo(422);
        String ref = JSON.readTree(upload("POST", "", "abc").body())
                .get("contentRef")
                .stringValue();
        assertThat(create(body("one", ",\"contentRef\":\"" + ref + "\"")).statusCode())
                .isEqualTo(422);
        // an upload belongs to its plan
        ensurePlan("artifacts-other");
        assertThat(send("POST", "/api/v1/plans/artifacts-other/artifact", JSON_TYPE, null, referencing(ref))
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
