package org.taskplan.server.api;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.net.http.HttpResponse;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;

/**
 * The built-in {@code close-reason} and {@code task-output-required} hooks on the HTTP write path (PRD.md, built-in hook
 * table and Built-in type: task). Each test uses its own plan.
 */
@SpringBootTest(webEnvironment = WebEnvironment.RANDOM_PORT)
class TaskCloseRulesTest extends HttpApiTest {

    private static final String OUTPUTS = "\"outputSummary\":\"did it\",\"outputFiles\":[]";

    private String tasks(String plan) {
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

    @Test
    void completingWithoutCloseReasonIsRejectedNamingTheField() throws IOException, InterruptedException {
        HttpResponse<String> response = create("close-a", "\"status\":\"completed\"," + OUTPUTS);

        assertThat(response.statusCode()).isEqualTo(422);
        assertThat(response.body()).contains("closeReason").contains("close-reason");
    }

    @Test
    void cancelingWithoutCloseReasonIsRejected() throws IOException, InterruptedException {
        HttpResponse<String> response = create("close-b", "\"status\":\"canceled\"," + OUTPUTS);

        assertThat(response.statusCode()).isEqualTo(422);
        assertThat(response.body()).contains("closeReason");
    }

    @Test
    void duplicateWithoutDuplicateOfIsRejected() throws IOException, InterruptedException {
        HttpResponse<String> response =
                create("close-c", "\"status\":\"canceled\",\"closeReason\":\"duplicate\"," + OUTPUTS);

        assertThat(response.statusCode()).isEqualTo(422);
        assertThat(response.body()).contains("duplicateOf");
    }

    @Test
    void completingWithoutOutputSummaryIsRejectedNamingTheField() throws IOException, InterruptedException {
        HttpResponse<String> response =
                create("close-d", "\"status\":\"completed\",\"closeReason\":\"done\",\"outputFiles\":[]");

        assertThat(response.statusCode()).isEqualTo(422);
        assertThat(response.body()).contains("outputSummary").contains("task-output-required");
    }

    @Test
    void blankOutputSummaryIsRejected() throws IOException, InterruptedException {
        HttpResponse<String> response = create(
                "close-e",
                "\"status\":\"completed\",\"closeReason\":\"done\",\"outputSummary\":\"  \",\"outputFiles\":[]");

        assertThat(response.statusCode()).isEqualTo(422);
        assertThat(response.body()).contains("outputSummary");
    }

    @Test
    void completingWithoutOutputFilesIsRejectedNamingTheField() throws IOException, InterruptedException {
        HttpResponse<String> response =
                create("close-f", "\"status\":\"completed\",\"closeReason\":\"done\",\"outputSummary\":\"did it\"");

        assertThat(response.statusCode()).isEqualTo(422);
        assertThat(response.body()).contains("outputFiles");
    }

    @Test
    void completingWithAllFieldsIsAccepted() throws IOException, InterruptedException {
        HttpResponse<String> response = create(
                "close-g",
                "\"status\":\"completed\",\"closeReason\":\"done\",\"outputSummary\":\"did it\","
                        + "\"outputFiles\":[\"server/a.java\"]");

        assertThat(response.statusCode()).isEqualTo(201);
    }

    @Test
    void duplicateWithDuplicateOfIsAccepted() throws IOException, InterruptedException {
        String original = idOf(create("close-h", "\"status\":\"unstarted\""));
        HttpResponse<String> response = create(
                "close-h",
                "\"status\":\"canceled\",\"closeReason\":\"duplicate\",\"duplicateOf\":\"" + original + "\","
                        + OUTPUTS);

        assertThat(response.statusCode()).isEqualTo(201);
    }

    @Test
    void openTaskNeedsNoCloseFields() throws IOException, InterruptedException {
        assertThat(create("close-i", "\"status\":\"unstarted\"").statusCode()).isEqualTo(201);
    }

    @Test
    void patchClosingAnOpenTaskIsCheckedAndNonClosingPatchesAreNot() throws IOException, InterruptedException {
        String id = idOf(create("close-j", "\"status\":\"started\""));

        HttpResponse<String> closing = patch("close-j", id, "{\"status\":\"completed\"}");
        assertThat(closing.statusCode()).isEqualTo(422);
        assertThat(closing.body()).contains("closeReason");

        assertThat(patch("close-j", id, "{\"title\":\"renamed\"}").statusCode()).isEqualTo(200);

        HttpResponse<String> closed = patch(
                "close-j",
                id,
                "{\"status\":\"completed\",\"closeReason\":\"done\",\"outputSummary\":\"did it\",\"outputFiles\":[]}");
        assertThat(closed.statusCode()).isEqualTo(200);
    }

    @Test
    void closedTaskKeepsAcceptingUnrelatedPatches() throws IOException, InterruptedException {
        String id = idOf(create(
                "close-k",
                "\"status\":\"completed\",\"closeReason\":\"done\",\"outputSummary\":\"did it\",\"outputFiles\":[]"));

        assertThat(patch("close-k", id, "{\"title\":\"later note\"}").statusCode())
                .isEqualTo(200);
        assertThat(patch("close-k", id, "{\"closeReason\":null}").statusCode()).isEqualTo(422);
    }

    @Test
    void builtinHookResourcesAreInTheRootPlan() throws IOException, InterruptedException {
        HttpResponse<String> hook = send("GET", "/api/v1/plans/root/admission-hook/close-reason", null, null, null);

        assertThat(hook.statusCode()).isEqualTo(200);
        assertThat(hook.body()).contains("\"builtin\":\"close-reason\"");
    }
}
