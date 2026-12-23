package org.taskplan.server.api;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.net.http.HttpResponse;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;

/**
 * The built-in {@code reference-visibility} hook on the HTTP write path (PRD.md, built-in hook table and Plan rules): a
 * reference field must name an object visible from the writing plan (same plan or an ancestor), in canonical form, and
 * not the object itself. Each test uses its own plans.
 */
@SpringBootTest(webEnvironment = WebEnvironment.RANDOM_PORT)
class TaskReferenceVisibilityTest extends HttpApiTest {

    private static final String OUTPUTS = "\"outputSummary\":\"did it\",\"outputFiles\":[]";

    private static String tasks(String plan) {
        return "/api/v1/plans/" + plan + "/task";
    }

    private HttpResponse<String> create(String plan, String fields) throws IOException, InterruptedException {
        ensurePlan(plan);
        return send("POST", tasks(plan), JSON_TYPE, null, "{\"title\":\"t\",\"spec\":\"s\"," + fields + "}");
    }

    private HttpResponse<String> patch(String plan, String id, String fields) throws IOException, InterruptedException {
        return send("PATCH", tasks(plan) + "/" + id, PATCH_TYPE, null, fields);
    }

    private static String idOf(HttpResponse<String> response) {
        return JSON.readTree(response.body()).get("id").stringValue();
    }

    /** Creates a plan and its parent chain: {@code ensurePlan} needs the parent to exist first. */
    private void ensureTree(String plan) throws IOException, InterruptedException {
        String[] parts = plan.split("\\.");
        String path = null;
        for (String part : parts) {
            path = path == null ? part : path + "." + part;
            ensurePlan(path);
        }
    }

    @Test
    void referenceToAnAncestorPlanIsAccepted() throws IOException, InterruptedException {
        ensureTree("refvis-a.b");
        String parent = idOf(create("refvis-a", "\"status\":\"unstarted\""));

        assertThat(create("refvis-a.b", "\"status\":\"unstarted\",\"parent\":\"" + parent + "\"")
                        .statusCode())
                .isEqualTo(201);
    }

    @Test
    void referenceToTheSamePlanIsAccepted() throws IOException, InterruptedException {
        String blocker = idOf(create("refvis-same", "\"status\":\"unstarted\""));

        assertThat(create("refvis-same", "\"status\":\"unstarted\",\"blockedBy\":[\"" + blocker + "\"]")
                        .statusCode())
                .isEqualTo(201);
    }

    @Test
    void referenceToASubPlanIsRejectedAsInvalidReference() throws IOException, InterruptedException {
        ensureTree("refvis-child.sub");
        String child = idOf(create("refvis-child.sub", "\"status\":\"unstarted\""));

        HttpResponse<String> response =
                create("refvis-child", "\"status\":\"unstarted\",\"blockedBy\":[\"" + child + "\"]");

        assertThat(response.statusCode()).isEqualTo(422);
        assertThat(response.body()).contains("invalid_reference").contains("blockedBy");
    }

    @Test
    void referenceToASiblingPlanIsRejected() throws IOException, InterruptedException {
        ensureTree("refvis-sib.left");
        ensurePlan("refvis-sib.right");
        String left = idOf(create("refvis-sib.left", "\"status\":\"unstarted\""));

        HttpResponse<String> response =
                create("refvis-sib.right", "\"status\":\"unstarted\",\"parent\":\"" + left + "\"");

        assertThat(response.statusCode()).isEqualTo(422);
        assertThat(response.body()).contains("invalid_reference").contains("parent");
    }

    @Test
    void referenceToAnotherRootPlanIsRejected() throws IOException, InterruptedException {
        String other = idOf(create("refvis-other-root", "\"status\":\"unstarted\""));

        HttpResponse<String> response =
                create("refvis-own-root", "\"status\":\"unstarted\",\"relatedTo\":[\"" + other + "\"]");

        assertThat(response.statusCode()).isEqualTo(422);
        assertThat(response.body()).contains("invalid_reference").contains("relatedTo");
    }

    @Test
    void danglingIdIsRejected() throws IOException, InterruptedException {
        HttpResponse<String> response =
                create("refvis-dangling", "\"status\":\"unstarted\",\"parent\":\"2026-12-22:987654\"");

        assertThat(response.statusCode()).isEqualTo(422);
        assertThat(response.body()).contains("invalid_reference").contains("does not exist");
    }

    @Test
    void shortIdIsRejected() throws IOException, InterruptedException {
        HttpResponse<String> response = create("refvis-short", "\"status\":\"unstarted\",\"parent\":\":123\"");

        assertThat(response.statusCode()).isEqualTo(422);
    }

    @Test
    void taskNamingItselfIsRejected() throws IOException, InterruptedException {
        String id = idOf(create("refvis-self", "\"status\":\"unstarted\""));

        HttpResponse<String> response = patch("refvis-self", id, "{\"relatedTo\":[\"" + id + "\"]}");

        assertThat(response.statusCode()).isEqualTo(422);
        assertThat(response.body()).contains("invalid_reference").contains("itself");
    }

    @Test
    void unrelatedPatchIsNotBlockedByAReferenceLeftDanglingByADelete() throws IOException, InterruptedException {
        String blocker = idOf(create("refvis-stale", "\"status\":\"unstarted\""));
        String id = idOf(create("refvis-stale", "\"status\":\"unstarted\",\"blockedBy\":[\"" + blocker + "\"]"));
        HttpResponse<String> deleted = send("DELETE", tasks("refvis-stale") + "/" + blocker, null, null, null);
        assertThat(deleted.statusCode()).isEqualTo(200);

        assertThat(patch("refvis-stale", id, "{\"title\":\"renamed\"}").statusCode())
                .isEqualTo(200);
    }

    @Test
    void completingATaskWithAValidReferenceIsAccepted() throws IOException, InterruptedException {
        String original = idOf(create("refvis-close", "\"status\":\"unstarted\""));
        HttpResponse<String> response = create(
                "refvis-close",
                "\"status\":\"canceled\",\"closeReason\":\"duplicate\",\"duplicateOf\":\"" + original + "\","
                        + OUTPUTS);

        assertThat(response.statusCode()).isEqualTo(201);
    }

    @Test
    void branchAndUrlOutputRefsAreNotChecked() throws IOException, InterruptedException {
        HttpResponse<String> response = create(
                "refvis-outrefs-free",
                "\"status\":\"unstarted\",\"outputRefs\":["
                        + "{\"kind\":\"branch\",\"ref\":\"taskplan/some-task\"},"
                        + "{\"kind\":\"url\",\"ref\":\"https://example.org/doc\"}]");

        assertThat(response.statusCode()).isEqualTo(201);
    }

    @Test
    void artifactOutputRefNamingAMissingArtifactIsRejected() throws IOException, InterruptedException {
        HttpResponse<String> response = create(
                "refvis-outrefs-art",
                "\"status\":\"unstarted\",\"outputRefs\":[{\"kind\":\"artifact\",\"ref\":\"missing-artifact\"}]");

        assertThat(response.statusCode()).isEqualTo(422);
        assertThat(response.body())
                .contains("invalid_reference")
                .contains("outputRefs")
                .contains("missing-artifact");
    }

    @Test
    void outputRefWithAnUnknownKindIsRejectedBySchema() throws IOException, InterruptedException {
        HttpResponse<String> response = create(
                "refvis-outrefs-kind", "\"status\":\"unstarted\",\"outputRefs\":[{\"kind\":\"result\",\"ref\":\"x\"}]");

        assertThat(response.statusCode()).isNotEqualTo(201);
        assertThat(response.body()).contains("outputRefs");
    }

    @Test
    void builtinReferenceVisibilityHookIsInTheRootPlan() throws IOException, InterruptedException {
        HttpResponse<String> hook =
                send("GET", "/api/v1/plans/root/admission-hook/reference-visibility", null, null, null);

        assertThat(hook.statusCode()).isEqualTo(200);
        assertThat(hook.body()).contains("\"builtin\":\"reference-visibility\"");
    }
}
