package org.taskplan.server.api;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.net.http.HttpResponse;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import tools.jackson.databind.JsonNode;

/** The built-in {@code comment} type over REST (PRD.md, Built-in type: comment). */
@SpringBootTest(webEnvironment = WebEnvironment.RANDOM_PORT)
class CommentEndpointTest extends HttpApiTest {

    private static final String PLAN = "cmt-a";
    private static final String OTHER_PLAN = "cmt-b";

    private String task;

    @BeforeEach
    void setUp() throws IOException, InterruptedException {
        ensurePlan(PLAN);
        ensurePlan(OTHER_PLAN);
        task = createDay(PLAN, "task", "{\"title\":\"t\",\"spec\":\"s\"}");
    }

    private String commentPath(String id) {
        return "/api/v1/plans/" + PLAN + "/comment" + (id == null ? "" : "/" + id);
    }

    @Test
    void createSetsTheTaskLabelDefaultKindAndAuthor() throws IOException, InterruptedException {
        HttpResponse<String> created =
                send("POST", commentPath(null), JSON_TYPE, null, "{\"task\":\"" + task + "\",\"body\":\"hello @bob\"}");
        assertThat(created.statusCode()).as(created.body()).isEqualTo(201);
        JsonNode comment = JSON.readTree(created.body());
        assertThat(comment.get("id").stringValue()).matches("\\d{4}-\\d{2}-\\d{2}:\\d+");
        assertThat(comment.get("kind").stringValue()).isEqualTo("comment");
        assertThat(comment.get("labels").get("task").stringValue()).isEqualTo(task);
        assertThat(comment.get("createdBy").stringValue()).isEqualTo("user:admin");
        assertThat(comment.get("body").stringValue()).isEqualTo("hello @bob");
    }

    @Test
    void listByTaskLabelReturnsTheTaskCommentsInTimeOrder() throws IOException, InterruptedException {
        String otherTask = createDay(PLAN, "task", "{\"title\":\"other\",\"spec\":\"s\"}");
        String first = createComment(task, "first");
        createComment(otherTask, "elsewhere");
        String second = createComment(task, "second");

        HttpResponse<String> listed =
                send("GET", commentPath(null) + "?labelSelector=task%3D" + task, null, null, null);
        assertThat(listed.statusCode()).isEqualTo(200);
        JsonNode items = JSON.readTree(listed.body()).get("items");
        assertThat(items).hasSize(2);
        assertThat(items.get(0).get("id").stringValue()).isEqualTo(first);
        assertThat(items.get(1).get("id").stringValue()).isEqualTo(second);
    }

    @Test
    void commentOnTaskInAnotherBranchIsRejectedByReferenceVisibility() throws IOException, InterruptedException {
        String hidden = createDay(OTHER_PLAN, "task", "{\"title\":\"hidden\",\"spec\":\"s\"}");
        HttpResponse<String> response =
                send("POST", commentPath(null), JSON_TYPE, null, "{\"task\":\"" + hidden + "\",\"body\":\"x\"}");
        assertThat(response.statusCode()).isEqualTo(422);
        assertThat(problemCode(response)).isEqualTo("invalid_reference");
    }

    @Test
    void kindIsImmutableOnEdit() throws IOException, InterruptedException {
        String id = createComment(task, "note");
        HttpResponse<String> current = send("GET", commentPath(id), null, null, null);
        String etag = current.headers().firstValue("ETag").orElseThrow();
        HttpResponse<String> patched =
                send("PATCH", commentPath(id), "application/merge-patch+json", etag, "{\"kind\":\"context\"}");
        assertThat(patched.statusCode()).isEqualTo(422);
    }

    @Test
    void adminMayEditTheBody() throws IOException, InterruptedException {
        String id = createComment(task, "draft");
        HttpResponse<String> current = send("GET", commentPath(id), null, null, null);
        String etag = current.headers().firstValue("ETag").orElseThrow();
        HttpResponse<String> patched =
                send("PATCH", commentPath(id), "application/merge-patch+json", etag, "{\"body\":\"final\"}");
        assertThat(patched.statusCode()).isEqualTo(200);
        assertThat(JSON.readTree(patched.body()).get("body").stringValue()).isEqualTo("final");
    }

    private String createComment(String taskId, String body) throws IOException, InterruptedException {
        return createDay(PLAN, "comment", "{\"task\":\"" + taskId + "\",\"body\":\"" + body + "\"}");
    }
}
