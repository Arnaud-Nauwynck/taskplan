package org.taskplan.server.api;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.net.http.HttpResponse;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import tools.jackson.databind.JsonNode;

/** Plan writes go through the same path as any resource write: dry run, finalizers, replace and patch. */
@SpringBootTest(webEnvironment = WebEnvironment.RANDOM_PORT)
class PlanWriteApiTest extends HttpApiTest {

    private static final String PLANS = "/api/v1/plans";
    private static final String MERGE_PATCH = "application/merge-patch+json";

    @BeforeEach
    void seed() throws IOException, InterruptedException {
        ensurePlan("pw");
    }

    @Test
    void aDryRunStoresNothing() throws IOException, InterruptedException {
        HttpResponse<String> created = send("POST", PLANS + "?dryRun=true", JSON_TYPE, null, "{\"id\":\"pw.dry\"}");
        assertThat(created.statusCode()).isEqualTo(201);
        assertThat(plan("pw.dry").statusCode()).isEqualTo(404);

        ensurePlan("pw.kept");
        assertThat(send("DELETE", PLANS + "/pw.kept?dryRun=true", null, null, null)
                        .statusCode())
                .isEqualTo(200);
        assertThat(plan("pw.kept").statusCode()).isEqualTo(200);
    }

    @Test
    void anIdempotencyKeyReplaysTheFirstResult() throws IOException, InterruptedException {
        HttpResponse<String> first = createWithKey("{\"id\":\"pw.once\"}");
        HttpResponse<String> again = createWithKey("{\"id\":\"pw.once\"}");
        assertThat(first.statusCode()).isEqualTo(201);
        assertThat(again.statusCode()).isEqualTo(201);
        assertThat(again.body()).isEqualTo(first.body());
        assertThat(createWithKey("{\"id\":\"pw.other\"}").statusCode()).isEqualTo(422);
    }

    private HttpResponse<String> createWithKey(String body) throws IOException, InterruptedException {
        return sendWithHeader("POST", PLANS, JSON_TYPE, "Idempotency-Key", "pw-key", body);
    }

    @Test
    void ownersAreRefused() throws IOException, InterruptedException {
        HttpResponse<String> response = send(
                "POST",
                PLANS,
                JSON_TYPE,
                null,
                "{\"id\":\"pw.owned\",\"ownerReferences\":[{\"type\":\"plan\",\"id\":\"pw\"}]}");
        assertThat(response.statusCode()).isEqualTo(400);
        assertThat(plan("pw.owned").statusCode()).isEqualTo(404);
    }

    @Test
    void labelsCanBeChangedByPatchAndReplace() throws IOException, InterruptedException {
        ensurePlan("pw.label");
        HttpResponse<String> patched =
                send("PATCH", PLANS + "/pw.label", MERGE_PATCH, null, "{\"labels\":{\"team\":\"a\"}}");
        assertThat(patched.statusCode()).isEqualTo(200);
        assertThat(JSON.readTree(patched.body()).at("/labels/team").stringValue())
                .isEqualTo("a");

        HttpResponse<String> replaced = send(
                "PUT",
                PLANS + "/pw.label",
                JSON_TYPE,
                patched.headers().firstValue("ETag").orElseThrow(),
                "{\"labels\":{\"team\":\"b\"}}");
        assertThat(replaced.statusCode()).isEqualTo(200);
        assertThat(JSON.readTree(plan("pw.label").body()).at("/labels/team").stringValue())
                .isEqualTo("b");
    }

    @Test
    void finalizersHoldADeletedPlanUntilRemoved() throws IOException, InterruptedException {
        HttpResponse<String> created =
                send("POST", PLANS, JSON_TYPE, null, "{\"id\":\"pw.held\",\"finalizers\":[\"x.io/cleanup\"]}");
        assertThat(created.statusCode()).isEqualTo(201);
        assertThat(JSON.readTree(created.body()).get("finalizers").size()).isEqualTo(1);

        HttpResponse<String> deleted = send("DELETE", PLANS + "/pw.held", null, null, null);
        assertThat(deleted.statusCode()).isEqualTo(202);
        JsonNode marked = JSON.readTree(plan("pw.held").body());
        assertThat(marked.has("deletionTime")).isTrue();

        HttpResponse<String> released = send(
                "PATCH",
                PLANS + "/pw.held",
                MERGE_PATCH,
                "\"" + marked.get("version").asLong() + "\"",
                "{\"finalizers\":[]}");
        assertThat(released.statusCode()).isEqualTo(200);
        assertThat(plan("pw.held").statusCode()).isEqualTo(404);
    }

    private HttpResponse<String> plan(String id) throws IOException, InterruptedException {
        return send("GET", PLANS + "/" + id, null, null, null);
    }
}
