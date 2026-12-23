package org.taskplan.server.api;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.net.http.HttpResponse;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import tools.jackson.databind.JsonNode;

/** {@code GET /plans/{plan}/task/{id}?include=...}, the aggregate behind {@code taskplan show --with} (PRD.md, CLI show). */
@SpringBootTest(webEnvironment = WebEnvironment.RANDOM_PORT)
class TaskShowEndpointTest extends HttpApiTest {

    private static final String PLAN = "show-a";
    private static final String CHILD_PLAN = "show-a.sub";

    private String blocker;
    private String task;

    @BeforeEach
    void setUp() throws IOException, InterruptedException {
        ensurePlan(PLAN);
        ensurePlan(CHILD_PLAN);
        blocker = createDay(PLAN, "task", "{\"title\":\"blocker\",\"spec\":\"s\"}");
        task = createDay(PLAN, "task", "{\"title\":\"main\",\"spec\":\"s\",\"blockedBy\":[\"" + blocker + "\"]}");
    }

    private String taskPath(String id, String query) {
        return "/api/v1/plans/" + PLAN + "/task/" + id + query;
    }

    private HttpResponse<String> get(String query) throws IOException, InterruptedException {
        return send("GET", taskPath(task, query), null, null, null);
    }

    @Test
    void withoutIncludeTheTaskIsReturnedAsPlainResource() throws IOException, InterruptedException {
        HttpResponse<String> response = get("");
        assertThat(response.statusCode()).isEqualTo(200);
        JsonNode body = JSON.readTree(response.body());
        assertThat(body.get("id").stringValue()).isEqualTo(task);
        assertThat(body.has("task")).isFalse();
    }

    @Test
    void includeReturnsOnlyTheRequestedMembers() throws IOException, InterruptedException {
        HttpResponse<String> response = get("?include=comments");
        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        JsonNode doc = JSON.readTree(response.body());
        assertThat(doc.get("task").get("id").stringValue()).isEqualTo(task);
        assertThat(doc.get("comments").isArray()).isTrue();
        assertThat(doc.has("context")).isFalse();
        assertThat(doc.has("lease")).isFalse();
        assertThat(doc.has("blockers")).isFalse();
    }

    @Test
    void commentsAndContextAreSplitByKind() throws IOException, InterruptedException {
        send(
                "POST",
                "/api/v1/plans/" + PLAN + "/comment",
                JSON_TYPE,
                null,
                "{\"task\":\"" + task + "\",\"body\":\"first\"}");
        send(
                "POST",
                "/api/v1/plans/" + PLAN + "/comment",
                JSON_TYPE,
                null,
                "{\"task\":\"" + task + "\",\"kind\":\"context\",\"body\":\"handoff\"}");

        JsonNode doc = JSON.readTree(get("?include=comments,context").body());
        assertThat(doc.get("comments")).hasSize(1);
        assertThat(doc.get("comments").get(0).get("body").stringValue()).isEqualTo("first");
        assertThat(doc.get("context")).hasSize(1);
        assertThat(doc.get("context").get(0).get("body").stringValue()).isEqualTo("handoff");
    }

    @Test
    void depsReturnBlockersAndDependants() throws IOException, InterruptedException {
        String dependant =
                createDay(PLAN, "task", "{\"title\":\"later\",\"spec\":\"s\",\"blockedBy\":[\"" + task + "\"]}");

        JsonNode doc = JSON.readTree(get("?include=deps").body());
        assertThat(doc.get("blockers")).hasSize(1);
        assertThat(doc.get("blockers").get(0).get("id").stringValue()).isEqualTo(blocker);
        assertThat(doc.get("blockers").get(0).get("title").stringValue()).isEqualTo("blocker");
        assertThat(doc.get("dependants")).hasSize(1);
        assertThat(doc.get("dependants").get(0).get("id").stringValue()).isEqualTo(dependant);
        assertThat(doc.get("dependants").get(0).get("title").stringValue()).isEqualTo("later");
    }

    @Test
    void leaseIsNullWithoutClaimAndHolderWhenClaimed() throws IOException, InterruptedException {
        // a claim is refused while the blocker is open (lease-ready-check), so this task has no blockers
        String free = createDay(PLAN, "task", "{\"title\":\"free\",\"spec\":\"s\"}");
        String freePath = taskPath(free, "?include=lease");
        JsonNode unclaimed =
                JSON.readTree(send("GET", freePath, null, null, null).body());
        assertThat(unclaimed.get("lease").isNull()).isTrue();

        HttpResponse<String> claimed = send(
                "POST",
                "/api/v1/plans/" + PLAN + "/lease",
                JSON_TYPE,
                null,
                "{\"id\":\"" + free + "\",\"resourceType\":\"task\",\"ttl\":\"PT10M\"}");
        assertThat(claimed.statusCode()).as(claimed.body()).isEqualTo(201);

        JsonNode claimedDoc =
                JSON.readTree(send("GET", freePath, null, null, null).body());
        assertThat(claimedDoc.get("lease").get("holder").stringValue()).isEqualTo("user:admin");
        assertThat(claimedDoc.get("lease").get("expireTime").stringValue()).isNotBlank();
    }

    @Test
    void includeIsRejectedForOtherTypesAndUnknownNames() throws IOException, InterruptedException {
        HttpResponse<String> unknown = get("?include=bogus");
        assertThat(unknown.statusCode()).isEqualTo(400);

        HttpResponse<String> otherType =
                send("GET", "/api/v1/plans/" + PLAN + "/comment/" + createComment(task), null, null, null);
        assertThat(otherType.statusCode()).isEqualTo(200);
        HttpResponse<String> notTask = send(
                "GET",
                "/api/v1/plans/" + PLAN + "/comment/" + createComment(task) + "?include=comments",
                null,
                null,
                null);
        assertThat(notTask.statusCode()).isEqualTo(400);
    }

    private String createComment(String taskId) throws IOException, InterruptedException {
        HttpResponse<String> created = send(
                "POST",
                "/api/v1/plans/" + PLAN + "/comment",
                JSON_TYPE,
                null,
                "{\"task\":\"" + taskId + "\",\"body\":\"note\"}");
        assertThat(created.statusCode()).isEqualTo(201);
        return JSON.readTree(created.body()).get("id").stringValue();
    }
}
