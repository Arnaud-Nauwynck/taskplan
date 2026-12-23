package org.taskplan.server.api;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import tools.jackson.databind.JsonNode;

/** End-to-end checks of the generic REST verbs: ETag, If-Match, merge-patch, problem bodies, canonical day ids. */
@SpringBootTest(webEnvironment = WebEnvironment.RANDOM_PORT)
class ResourceControllerTest extends HttpApiTest {

    @BeforeEach
    void plan() throws IOException, InterruptedException {
        ensurePlan("proj");
        ensureType("{\"id\":\"note\",\"idStrategy\":\"name\",\"scope\":\"plan\"}");
    }

    @Test
    void createGetReplaceAndDeleteDayIdResource() throws IOException, InterruptedException {
        HttpResponse<String> created =
                send("POST", "/api/v1/plans/proj/task", JSON_TYPE, null, "{\"title\":\"first\"}");
        assertThat(created.statusCode()).isEqualTo(201);
        JsonNode task = JSON.readTree(created.body());
        String id = task.get("id").stringValue();
        assertThat(id).matches("\\d{4}-\\d{2}-\\d{2}:\\d+");
        assertThat(task.get("plan").stringValue()).isEqualTo("proj");
        assertThat(task.get("createdBy").stringValue()).isEqualTo("anonymous");
        assertThat(created.headers().firstValue("Location")).hasValue("/api/v1/plans/proj/task/" + id);
        String etag = created.headers().firstValue("ETag").orElseThrow();
        assertThat(etag).matches("\"\\d+\"");

        HttpResponse<String> fetched = send("GET", "/api/v1/plans/proj/task/" + id, null, null, null);
        assertThat(fetched.statusCode()).isEqualTo(200);
        assertThat(JSON.readTree(fetched.body()).get("title").stringValue()).isEqualTo("first");

        HttpResponse<String> replaced =
                send("PUT", "/api/v1/plans/proj/task/" + id, JSON_TYPE, etag, "{\"title\":\"second\"}");
        assertThat(replaced.statusCode()).isEqualTo(200);
        assertThat(JSON.readTree(replaced.body()).get("createdTime")).isEqualTo(task.get("createdTime"));
        String newEtag = replaced.headers().firstValue("ETag").orElseThrow();
        assertThat(newEtag).isNotEqualTo(etag);

        HttpResponse<String> deleted = send("DELETE", "/api/v1/plans/proj/task/" + id, null, newEtag, null);
        assertThat(deleted.statusCode()).isEqualTo(200);
        assertThat(JSON.readTree(deleted.body()).get("title").stringValue()).isEqualTo("second");
        assertThat(send("GET", "/api/v1/plans/proj/task/" + id, null, null, null)
                        .statusCode())
                .isEqualTo(404);
    }

    @Test
    void staleIfMatchOnReplaceIsAVersionConflict() throws IOException, InterruptedException {
        String id = createDay("proj", "task", "{\"title\":\"x\"}");
        String path = "/api/v1/plans/proj/task/" + id;
        HttpResponse<String> current = send("GET", path, null, null, null);
        String etag = current.headers().firstValue("ETag").orElseThrow();
        assertThat(send("PUT", path, JSON_TYPE, etag, "{\"title\":\"y\"}").statusCode())
                .isEqualTo(200);

        HttpResponse<String> stale = send("PUT", path, JSON_TYPE, etag, "{\"title\":\"z\"}");
        assertThat(stale.statusCode()).isEqualTo(409);
        assertThat(problemCode(stale)).isEqualTo("version_conflict");
    }

    @Test
    void replaceWithoutAnyPreconditionIsRejected() throws IOException, InterruptedException {
        String id = createDay("proj", "task", "{\"title\":\"x\"}");
        HttpResponse<String> response =
                send("PUT", "/api/v1/plans/proj/task/" + id, JSON_TYPE, null, "{\"title\":\"y\"}");
        assertThat(response.statusCode()).isEqualTo(400);
        assertThat(problemCode(response)).isEqualTo("invalid");
    }

    @Test
    void replaceAcceptsVersionInBody() throws IOException, InterruptedException {
        String id = createDay("proj", "task", "{\"title\":\"x\"}");
        String path = "/api/v1/plans/proj/task/" + id;
        long version = JSON.readTree(send("GET", path, null, null, null).body())
                .get("version")
                .longValue();
        HttpResponse<String> replaced =
                send("PUT", path, JSON_TYPE, null, "{\"version\":" + version + ",\"title\":\"y\"}");
        assertThat(replaced.statusCode()).isEqualTo(200);
    }

    @Test
    void mergePatchMergesBodyAndRemovesNullFields() throws IOException, InterruptedException {
        String id = createDay("proj", "task", "{\"title\":\"x\",\"priority\":2,\"spec\":{\"a\":1,\"b\":2}}");
        String path = "/api/v1/plans/proj/task/" + id;
        HttpResponse<String> patched =
                send("PATCH", path, PATCH_TYPE, null, "{\"priority\":null,\"spec\":{\"b\":3,\"c\":4}}");
        assertThat(patched.statusCode()).isEqualTo(200);
        JsonNode result = JSON.readTree(patched.body());
        assertThat(result.get("title").stringValue()).isEqualTo("x");
        assertThat(result.has("priority")).isFalse();
        assertThat(result.get("spec").get("a").longValue()).isEqualTo(1);
        assertThat(result.get("spec").get("b").longValue()).isEqualTo(3);
        assertThat(result.get("spec").get("c").longValue()).isEqualTo(4);
    }

    @Test
    void mergePatchWithoutIfMatchAppliesToLatestVersion() throws IOException, InterruptedException {
        String id = createDay("proj", "task", "{\"title\":\"x\"}");
        String path = "/api/v1/plans/proj/task/" + id;
        send("PATCH", path, PATCH_TYPE, null, "{\"labels\":{\"ready\":\"true\"}}");
        HttpResponse<String> patched = send("PATCH", path, PATCH_TYPE, null, "{\"title\":\"y\"}");
        assertThat(patched.statusCode()).isEqualTo(200);
        JsonNode result = JSON.readTree(patched.body());
        assertThat(result.get("title").stringValue()).isEqualTo("y");
        assertThat(result.get("labels").get("ready").stringValue()).isEqualTo("true");
    }

    @Test
    void mergePatchWithStaleIfMatchIsAVersionConflict() throws IOException, InterruptedException {
        String id = createDay("proj", "task", "{\"title\":\"x\"}");
        String path = "/api/v1/plans/proj/task/" + id;
        String etag =
                send("GET", path, null, null, null).headers().firstValue("ETag").orElseThrow();
        send("PATCH", path, PATCH_TYPE, null, "{\"title\":\"y\"}");
        HttpResponse<String> stale = send("PATCH", path, PATCH_TYPE, etag, "{\"title\":\"z\"}");
        assertThat(stale.statusCode()).isEqualTo(409);
        assertThat(problemCode(stale)).isEqualTo("version_conflict");
    }

    @Test
    void mergePatchCannotTouchServerFields() throws IOException, InterruptedException {
        String id = createDay("proj", "task", "{\"title\":\"x\"}");
        HttpResponse<String> response =
                send("PATCH", "/api/v1/plans/proj/task/" + id, PATCH_TYPE, null, "{\"createdBy\":\"someone\"}");
        assertThat(response.statusCode()).isEqualTo(400);
        assertThat(problemCode(response)).isEqualTo("invalid");
    }

    @Test
    void mergePatchNeedsTheMergePatchContentType() throws IOException, InterruptedException {
        String id = createDay("proj", "task", "{\"title\":\"x\"}");
        HttpResponse<String> response =
                send("PATCH", "/api/v1/plans/proj/task/" + id, JSON_TYPE, null, "{\"title\":\"y\"}");
        assertThat(response.statusCode()).isEqualTo(415);
    }

    @Test
    void unknownTypeIsNotFoundWithItsOwnCode() throws IOException, InterruptedException {
        HttpResponse<String> response = send("POST", "/api/v1/plans/proj/widget", JSON_TYPE, null, "{}");
        assertThat(response.statusCode()).isEqualTo(404);
        assertThat(problemCode(response)).isEqualTo("unknown_type");
    }

    @Test
    void missingResourceIsNotFound() throws IOException, InterruptedException {
        HttpResponse<String> response = send("GET", "/api/v1/plans/proj/task/2026-01-01:999", null, null, null);
        assertThat(response.statusCode()).isEqualTo(404);
        assertThat(problemCode(response)).isEqualTo("not_found");
    }

    @Test
    void dayIdCannotBeChosenByTheClient() throws IOException, InterruptedException {
        HttpResponse<String> response = send("POST", "/api/v1/plans/proj/task", JSON_TYPE, null, "{\"id\":\"x\"}");
        assertThat(response.statusCode()).isEqualTo(400);
    }

    @Test
    void nameIdIsRequiredAndCreateConflictsOnDuplicate() throws IOException, InterruptedException {
        HttpResponse<String> missing = send("POST", "/api/v1/plans/proj/note", JSON_TYPE, null, "{\"text\":\"a\"}");
        assertThat(missing.statusCode()).isEqualTo(400);

        HttpResponse<String> created =
                send("POST", "/api/v1/plans/proj/note", JSON_TYPE, null, "{\"id\":\"n-1\",\"text\":\"a\"}");
        assertThat(created.statusCode()).isEqualTo(201);
        HttpResponse<String> duplicate =
                send("POST", "/api/v1/plans/proj/note", JSON_TYPE, null, "{\"id\":\"n-1\",\"text\":\"b\"}");
        assertThat(duplicate.statusCode()).isEqualTo(409);
        assertThat(problemCode(duplicate)).isEqualTo("already_exists");
    }

    @Test
    void retriedCreateWithSameKeyReturnsTheFirstResult() throws IOException, InterruptedException {
        String key = "retry-" + System.nanoTime();
        HttpResponse<String> first = sendWithHeader(
                "POST", "/api/v1/plans/proj/task", JSON_TYPE, "Idempotency-Key", key, "{\"title\":\"once\"}");
        assertThat(first.statusCode()).isEqualTo(201);
        HttpResponse<String> retry = sendWithHeader(
                "POST", "/api/v1/plans/proj/task", JSON_TYPE, "Idempotency-Key", key, "{\"title\":\"once\"}");
        assertThat(retry.statusCode()).isEqualTo(201);
        assertThat(retry.body()).isEqualTo(first.body());
        assertThat(retry.headers().firstValue("Location"))
                .isEqualTo(first.headers().firstValue("Location"));
        assertThat(retry.headers().firstValue("ETag")).isEqualTo(first.headers().firstValue("ETag"));
    }

    @Test
    void sameKeyWithDifferentBodyIsAMismatch() throws IOException, InterruptedException {
        String key = "mismatch-" + System.nanoTime();
        assertThat(sendWithHeader(
                                "POST",
                                "/api/v1/plans/proj/task",
                                JSON_TYPE,
                                "Idempotency-Key",
                                key,
                                "{\"title\":\"a\"}")
                        .statusCode())
                .isEqualTo(201);
        HttpResponse<String> other = sendWithHeader(
                "POST", "/api/v1/plans/proj/task", JSON_TYPE, "Idempotency-Key", key, "{\"title\":\"b\"}");
        assertThat(other.statusCode()).isEqualTo(422);
        assertThat(problemCode(other)).isEqualTo("idempotency_mismatch");
    }

    @Test
    void sameKeyInAnotherPlanIsAMismatch() throws IOException, InterruptedException {
        ensurePlan("other");
        String key = "plan-" + System.nanoTime();
        assertThat(sendWithHeader(
                                "POST",
                                "/api/v1/plans/proj/task",
                                JSON_TYPE,
                                "Idempotency-Key",
                                key,
                                "{\"title\":\"a\"}")
                        .statusCode())
                .isEqualTo(201);
        HttpResponse<String> elsewhere = sendWithHeader(
                "POST", "/api/v1/plans/other/task", JSON_TYPE, "Idempotency-Key", key, "{\"title\":\"a\"}");
        assertThat(elsewhere.statusCode()).isEqualTo(422);
        assertThat(problemCode(elsewhere)).isEqualTo("idempotency_mismatch");
    }

    @Test
    void differentKeysCreateDifferentResources() throws IOException, InterruptedException {
        String first = JSON.readTree(sendWithHeader(
                                "POST",
                                "/api/v1/plans/proj/task",
                                JSON_TYPE,
                                "Idempotency-Key",
                                "k1-" + System.nanoTime(),
                                "{}")
                        .body())
                .get("id")
                .stringValue();
        String second = JSON.readTree(sendWithHeader(
                                "POST",
                                "/api/v1/plans/proj/task",
                                JSON_TYPE,
                                "Idempotency-Key",
                                "k2-" + System.nanoTime(),
                                "{}")
                        .body())
                .get("id")
                .stringValue();
        assertThat(second).isNotEqualTo(first);
    }

    @Test
    void tooLongIdempotencyKeyIsRejected() throws IOException, InterruptedException {
        HttpResponse<String> response =
                sendWithHeader("POST", "/api/v1/plans/proj/task", JSON_TYPE, "Idempotency-Key", "x".repeat(256), "{}");
        assertThat(response.statusCode()).isEqualTo(400);
        assertThat(problemCode(response)).isEqualTo("invalid");
    }

    /**
     * C10: two writers patch disjoint fields of one task 1000 times each, concurrently, without a precondition. Every patch
     * must succeed and neither writer's last value may be lost.
     */
    @Test
    void disjointMergePatchesFromConcurrentWritersLoseNoUpdate() throws Exception {
        String id = createDay("proj", "task", "{\"title\":\"shared\"}");
        String path = "/api/v1/plans/proj/task/" + id;
        int rounds = 1000;
        ExecutorService writers = Executors.newFixedThreadPool(2);
        try {
            List<Future<List<Integer>>> results = new ArrayList<>();
            for (String field : List.of("agent", "runner")) {
                results.add(writers.submit(() -> {
                    List<Integer> statuses = new ArrayList<>();
                    for (int i = 1; i <= rounds; i++) {
                        statuses.add(send("PATCH", path, PATCH_TYPE, null, "{\"" + field + "\":{\"n\":" + i + "}}")
                                .statusCode());
                    }
                    return statuses;
                }));
            }
            for (Future<List<Integer>> result : results) {
                assertThat(result.get()).hasSize(rounds).containsOnly(200);
            }
        } finally {
            writers.shutdownNow();
        }
        JsonNode task = JSON.readTree(send("GET", path, null, null, null).body());
        assertThat(task.get("agent").get("n").asInt()).isEqualTo(rounds);
        assertThat(task.get("runner").get("n").asInt()).isEqualTo(rounds);
        assertThat(task.get("title").stringValue()).isEqualTo("shared");
    }

    @Test
    void invalidPlanIsRejected() throws IOException, InterruptedException {
        HttpResponse<String> response = send("POST", "/api/v1/plans/Bad_Plan/task", JSON_TYPE, null, "{}");
        assertThat(response.statusCode()).isEqualTo(400);
    }
}
