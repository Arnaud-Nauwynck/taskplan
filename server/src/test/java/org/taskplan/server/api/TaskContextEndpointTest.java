package org.taskplan.server.api;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import tools.jackson.databind.JsonNode;

/**
 * {@code GET /plans/{plan}/task/{id}/context} (PRD.md, Context query: outputs of preceding tasks) on a diamond DAG:
 * {@code a} blocks {@code b} and {@code c}, which both block {@code d}.
 */
@SpringBootTest(webEnvironment = WebEnvironment.RANDOM_PORT)
class TaskContextEndpointTest extends HttpApiTest {

    private static final String PLAN = "ctx-a";

    private String a;
    private String b;
    private String c;
    private String d;

    @BeforeEach
    void setUp() throws IOException, InterruptedException {
        ensurePlan(PLAN);
        a = completed("first", "aaaa", "[\"src/a.java\"]", "[]");
        b = completed("second", "bbbbbb", "[\"src/b.java\",\"src/shared.java\"]", "[\"" + a + "\"]");
        c = completed("third", "cc", "[\"src/shared.java\"]", "[\"" + a + "\"]");
        d = createDay(
                PLAN, "task", "{\"title\":\"fourth\",\"spec\":\"s\",\"blockedBy\":[\"" + b + "\",\"" + c + "\"]}");
    }

    /** A completed task with an output; its blockers are given as a JSON array text. */
    private String completed(String title, String summary, String files, String blockedBy)
            throws IOException, InterruptedException {
        return createDay(
                PLAN,
                "task",
                "{\"title\":\""
                        + title
                        + "\",\"spec\":\"s\",\"status\":\"completed\",\"closeReason\":\"done\",\"outputSummary\":\""
                        + summary
                        + "\",\"outputFiles\":"
                        + files
                        + ",\"blockedBy\":"
                        + blockedBy
                        + "}");
    }

    private HttpResponse<String> context(String query) throws IOException, InterruptedException {
        return send("GET", "/api/v1/plans/" + PLAN + "/task/" + d + "/context" + query, null, null, null);
    }

    private JsonNode doc(String query) throws IOException, InterruptedException {
        HttpResponse<String> response = context(query);
        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        return JSON.readTree(response.body());
    }

    @Test
    void predecessorsAreInTopologicalOrderWithDepths() throws IOException, InterruptedException {
        JsonNode doc = doc("");
        assertThat(doc.get("task").stringValue()).isEqualTo(d);
        JsonNode predecessors = doc.get("predecessors");
        assertThat(ids(predecessors)).containsExactly(a, b, c);
        assertThat(predecessors.get(0).get("depth").asInt()).isEqualTo(2);
        assertThat(predecessors.get(1).get("depth").asInt()).isEqualTo(1);
        assertThat(predecessors.get(2).get("depth").asInt()).isEqualTo(1);
        assertThat(predecessors.get(1).get("title").stringValue()).isEqualTo("second");
        assertThat(predecessors.get(1).get("status").stringValue()).isEqualTo("completed");
        assertThat(predecessors.get(1).get("closeReason").stringValue()).isEqualTo("done");
        assertThat(predecessors.get(1).get("outputSummary").stringValue()).isEqualTo("bbbbbb");
        assertThat(predecessors.get(1).get("outputFiles")).hasSize(2);
        assertThat(predecessors.get(1).get("outputRefs").isArray()).isTrue();
        assertThat(doc.get("pending")).isEmpty();
        assertThat(doc.get("truncated").asBoolean()).isFalse();
        assertThat(doc.has("parents")).isFalse();
    }

    @Test
    void depthLimitsTheWalk() throws IOException, InterruptedException {
        JsonNode doc = doc("?depth=1");
        assertThat(ids(doc.get("predecessors"))).containsExactly(b, c);
        assertThat(doc.get("predecessors").get(0).get("depth").asInt()).isEqualTo(1);
    }

    @Test
    void filesAreTheUnionWithTheTasksThatModifiedThem() throws IOException, InterruptedException {
        JsonNode files = doc("").get("files");
        assertThat(files).hasSize(3);
        assertThat(files.get(0).get("path").stringValue()).isEqualTo("src/a.java");
        assertThat(files.get(0).get("tasks").get(0).stringValue()).isEqualTo(a);
        JsonNode shared = files.get(2);
        assertThat(shared.get("path").stringValue()).isEqualTo("src/shared.java");
        assertThat(ids(shared.get("tasks"))).containsExactly(b, c);
    }

    @Test
    void openPredecessorsAreListedAsPendingOnly() throws IOException, InterruptedException {
        String open = createDay(PLAN, "task", "{\"title\":\"open\",\"spec\":\"s\"}");
        JsonNode withOpen = JSON.readTree(send(
                        "PATCH",
                        "/api/v1/plans/" + PLAN + "/task/" + d,
                        "application/merge-patch+json",
                        null,
                        "{\"blockedBy\":[\"" + b + "\",\"" + c + "\",\"" + open + "\"]}")
                .body());
        assertThat(withOpen.get("blockedBy")).hasSize(3);

        JsonNode doc = doc("");
        assertThat(ids(doc.get("predecessors"))).containsExactly(a, b, c);
        assertThat(doc.get("pending").get(0).get("id").stringValue()).isEqualTo(open);
        assertThat(doc.get("pending").get(0).get("status").stringValue()).isEqualTo("unstarted");

        JsonNode all = doc("?status=all");
        assertThat(ids(all.get("predecessors"))).contains(open);
        assertThat(ids(all.get("pending"))).containsExactly(open);
    }

    @Test
    void parentsAreListedNearestFirstWhenRequested() throws IOException, InterruptedException {
        String epic = createDay(PLAN, "task", "{\"title\":\"epic\",\"spec\":\"s\"}");
        String child = createDay(
                PLAN,
                "task",
                "{\"title\":\"child\",\"spec\":\"s\",\"parent\":\"" + epic + "\",\"blockedBy\":[\"" + a + "\"]}");
        JsonNode doc = JSON.readTree(
                send("GET", "/api/v1/plans/" + PLAN + "/task/" + child + "/context?parents=true", null, null, null)
                        .body());
        assertThat(ids(doc.get("parents"))).containsExactly(epic);
        assertThat(doc.get("parents").get(0).get("depth").asInt()).isEqualTo(1);
        assertThat(ids(doc.get("predecessors"))).containsExactly(a);
    }

    @Test
    void maxCharsCutsTheDeepestSummaryFirst() throws IOException, InterruptedException {
        // total 12 characters; 8 allowed: the depth-2 summary "aaaa" loses its 4 characters
        JsonNode doc = doc("?maxChars=8");
        assertThat(doc.get("truncated").asBoolean()).isTrue();
        assertThat(summary(doc, a)).isNull();
        assertThat(summary(doc, b)).isEqualTo("bbbbbb");
        assertThat(summary(doc, c)).isEqualTo("cc");
    }

    @Test
    void maxCharsCutsTheOldestOfEqualDepthAfterTheDeepest() throws IOException, InterruptedException {
        // total 12, 5 allowed: a loses 4 (depth 2), then b, the older depth-1 summary, loses 3
        JsonNode doc = doc("?maxChars=5");
        assertThat(doc.get("truncated").asBoolean()).isTrue();
        assertThat(summary(doc, a)).isNull();
        assertThat(summary(doc, b)).isEqualTo("bbb");
        assertThat(summary(doc, c)).isEqualTo("cc");
    }

    @Test
    void maxCharsAboveTheTotalLeavesEverythingAsIs() throws IOException, InterruptedException {
        JsonNode doc = doc("?maxChars=100");
        assertThat(doc.get("truncated").asBoolean()).isFalse();
        assertThat(summary(doc, a)).isEqualTo("aaaa");
    }

    @Test
    void aTaskWithoutBlockersHasNoPredecessors() throws IOException, InterruptedException {
        String alone = createDay(PLAN, "task", "{\"title\":\"alone\",\"spec\":\"s\"}");
        JsonNode doc =
                JSON.readTree(send("GET", "/api/v1/plans/" + PLAN + "/task/" + alone + "/context", null, null, null)
                        .body());
        assertThat(doc.get("predecessors")).isEmpty();
        assertThat(doc.get("pending")).isEmpty();
        assertThat(doc.get("files")).isEmpty();
    }

    @Test
    void invalidParametersAreRefused() throws IOException, InterruptedException {
        assertThat(context("?depth=0").statusCode()).isEqualTo(400);
        assertThat(context("?depth=two").statusCode()).isEqualTo(400);
        assertThat(context("?status=open").statusCode()).isEqualTo(400);
        assertThat(context("?parents=yes").statusCode()).isEqualTo(400);
        assertThat(context("?maxChars=-1").statusCode()).isEqualTo(400);
    }

    @Test
    void anUnknownTaskIsNotFound() throws IOException, InterruptedException {
        HttpResponse<String> response =
                send("GET", "/api/v1/plans/" + PLAN + "/task/2099-01-01:999/context", null, null, null);
        assertThat(response.statusCode()).isEqualTo(404);
    }

    private static List<String> ids(JsonNode array) {
        List<String> out = new ArrayList<>();
        array.forEach(item -> out.add(item.get("id") != null ? item.get("id").stringValue() : item.stringValue()));
        return out;
    }

    private static String summary(JsonNode doc, String id) {
        for (JsonNode item : doc.get("predecessors")) {
            if (item.get("id").stringValue().equals(id)) {
                return item.get("outputSummary").isNull()
                        ? null
                        : item.get("outputSummary").stringValue();
            }
        }
        throw new AssertionError("no predecessor " + id);
    }
}
