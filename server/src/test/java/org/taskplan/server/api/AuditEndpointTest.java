package org.taskplan.server.api;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.net.http.HttpResponse;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import tools.jackson.databind.JsonNode;

/** The activity history endpoint: every REST write is audited, and the endpoint filters and pages the records. */
@SpringBootTest(webEnvironment = WebEnvironment.RANDOM_PORT)
class AuditEndpointTest extends HttpApiTest {

    @BeforeEach
    void plan() throws IOException, InterruptedException {
        ensurePlan("audited");
    }

    @Test
    void restWritesAppearInTheAuditLogWithVerbDiffAndRequestId() throws IOException, InterruptedException {
        String id = createDay("audited", "task", "{\"title\":\"first\",\"spec\":\"s\"}");
        String path = "/api/v1/plans/audited/task/" + id;
        // the ready operator may label the new task between the read and the patch: read again on a version conflict
        // (a rejected write leaves no audit record)
        HttpResponse<String> response;
        int attempts = 0;
        do {
            String etag = send("GET", path, null, null, null)
                    .headers()
                    .firstValue("ETag")
                    .orElseThrow();
            response = send("PATCH", path, "application/merge-patch+json", etag, "{\"title\":\"second\"}");
        } while (response.statusCode() == 409 && ++attempts < 5);
        assertThat(response.statusCode()).isEqualTo(200);

        // the ready operator also labels the task of this top-level plan: its own writes are not part of this check
        JsonNode page =
                JSON.readTree(send("GET", "/api/v1/audit?type=task&id=" + id + "&actor=user:admin", null, null, null)
                        .body());
        assertThat(page.get("items")).hasSize(2);
        JsonNode created = page.get("items").get(0);
        JsonNode patched = page.get("items").get(1);
        assertThat(created.get("verb").stringValue()).isEqualTo("create");
        assertThat(created.get("actor").stringValue()).isEqualTo("user:admin");
        assertThat(patched.get("verb").stringValue()).isEqualTo("patch");
        assertThat(patched.get("plan").stringValue()).isEqualTo("audited");
        assertThat(patched.get("requestId").stringValue()).isNotBlank();
        assertThat(patched.get("patch"))
                .extracting(n -> n.get("path").stringValue())
                .contains("/title");
        assertThat(page.get("continue").isNull()).isTrue();
    }

    @Test
    void clientRequestIdIsRecordedAndPagingResumes() throws IOException, InterruptedException {
        HttpResponse<String> created = sendWithHeader(
                "POST",
                "/api/v1/plans/audited/task",
                JSON_TYPE,
                "X-Request-Id",
                "req-A",
                "{\"title\":\"one\",\"spec\":\"s\"}");
        assertThat(created.statusCode()).isEqualTo(201);
        String id = JSON.readTree(created.body()).get("id").stringValue();
        String path = "/api/v1/plans/audited/task/" + id;
        assertThat(sendWithHeader("PATCH", path, PATCH_TYPE, "X-Request-Id", "req-B", "{\"title\":\"two\"}")
                        .statusCode())
                .isEqualTo(200);

        JsonNode page =
                JSON.readTree(send("GET", "/api/v1/audit?limit=1&id=" + id + "&actor=user:admin", null, null, null)
                        .body());
        assertThat(page.get("items")).hasSize(1);
        assertThat(page.get("items").get(0).get("requestId").stringValue()).isEqualTo("req-A");
        String token = page.get("continue").stringValue();

        JsonNode next = JSON.readTree(
                send("GET", "/api/v1/audit?limit=1&id=" + id + "&actor=user:admin&continue=" + token, null, null, null)
                        .body());
        assertThat(next.get("items").get(0).get("requestId").stringValue()).isEqualTo("req-B");
        assertThat(next.get("items").get(0).get("verb").stringValue()).isEqualTo("patch");
    }

    @Test
    void badLimitAndSinceAreRejected() throws IOException, InterruptedException {
        assertThat(send("GET", "/api/v1/audit?limit=0", null, null, null).statusCode())
                .isEqualTo(400);
        assertThat(send("GET", "/api/v1/audit?since=yesterday", null, null, null)
                        .statusCode())
                .isEqualTo(400);
    }
}
