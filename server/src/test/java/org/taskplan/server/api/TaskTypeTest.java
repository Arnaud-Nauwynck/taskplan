package org.taskplan.server.api;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.InputStream;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import tools.jackson.databind.JsonNode;

/**
 * The built-in {@code task} type (PRD.md, Built-in type: task): the PRD example validates, invalid field values are
 * rejected, and the printer columns are served by the type resource.
 */
@SpringBootTest(webEnvironment = WebEnvironment.RANDOM_PORT)
class TaskTypeTest extends HttpApiTest {

    private static final String TASKS = "/api/v1/plans/task-type/task";

    @BeforeEach
    void plan() throws IOException, InterruptedException {
        ensurePlan("task-type");
    }

    @Test
    void prdExampleValidates() throws IOException, InterruptedException {
        // The example names a parent and a blocker that must exist (reference-visibility): create them, then point the
        // example at their real ids, since day ids are server-generated.
        String parent = JSON.readTree(send("POST", TASKS, JSON_TYPE, null, "{\"title\":\"p\",\"spec\":\"s\"}")
                        .body())
                .get("id")
                .stringValue();
        String blocker = JSON.readTree(send("POST", TASKS, JSON_TYPE, null, "{\"title\":\"b\",\"spec\":\"s\"}")
                        .body())
                .get("id")
                .stringValue();
        String example = fixture().replace("2026-12-18:40", parent).replace("2026-12-19:97", blocker);
        HttpResponse<String> created = send("POST", TASKS, JSON_TYPE, null, example);
        assertThat(created.statusCode()).isEqualTo(201);
        JsonNode task = JSON.readTree(created.body());
        assertThat(task.get("id").stringValue()).matches("\\d{4}-\\d{2}-\\d{2}:\\d+");
        assertThat(task.get("estimatedDuration").stringValue()).isEqualTo("PT2H");
    }

    @Test
    void minimalTaskWithTitleAndSpecValidates() throws IOException, InterruptedException {
        HttpResponse<String> created = send("POST", TASKS, JSON_TYPE, null, "{\"title\":\"t\",\"spec\":\"s\"}");
        assertThat(created.statusCode()).isEqualTo(201);
    }

    @Test
    void missingSpecIsRejected() throws IOException, InterruptedException {
        assertRejected("{\"title\":\"t\"}");
    }

    @Test
    void multiLineTitleIsRejected() throws IOException, InterruptedException {
        assertRejected("{\"title\":\"one\\ntwo\",\"spec\":\"s\"}");
    }

    @Test
    void unknownStatusIsRejected() throws IOException, InterruptedException {
        assertRejected("{\"title\":\"t\",\"spec\":\"s\",\"status\":\"done\"}");
    }

    @Test
    void priorityOutsideZeroToFourIsRejected() throws IOException, InterruptedException {
        assertRejected("{\"title\":\"t\",\"spec\":\"s\",\"priority\":5}");
    }

    @Test
    void invalidDurationIsRejected() throws IOException, InterruptedException {
        assertRejected("{\"title\":\"t\",\"spec\":\"s\",\"estimatedDuration\":\"2 hours\"}");
    }

    @Test
    void difficultyOutsideOneToFiveIsRejected() throws IOException, InterruptedException {
        assertRejected("{\"title\":\"t\",\"spec\":\"s\",\"estimatedDifficulty\":0}");
    }

    @Test
    void malformedDayIdReferenceIsRejected() throws IOException, InterruptedException {
        assertRejected("{\"title\":\"t\",\"spec\":\"s\",\"parent\":\"not-an-id\"}");
    }

    @Test
    void duplicateBlockersAreRejected() throws IOException, InterruptedException {
        assertRejected("{\"title\":\"t\",\"spec\":\"s\",\"blockedBy\":[\"2026-12-19:1\",\"2026-12-19:1\"]}");
    }

    @Test
    void executionFieldsAreAccepted() throws IOException, InterruptedException {
        String body = "{\"title\":\"t\",\"spec\":\"s\",\"maxAttempts\":5,\"timeout\":\"PT30M\","
                + "\"workspaceSelector\":{\"pool\":\"taskplan-backend\",\"gpu\":\"true\"},"
                + "\"paths\":[\"server\",\"client/src\"]}";
        HttpResponse<String> created = send("POST", TASKS, JSON_TYPE, null, body);
        assertThat(created.statusCode()).isEqualTo(201);
        JsonNode task = JSON.readTree(created.body());
        assertThat(task.get("maxAttempts").intValue()).isEqualTo(5);
        assertThat(task.get("timeout").stringValue()).isEqualTo("PT30M");
        assertThat(task.get("workspaceSelector").get("pool").stringValue()).isEqualTo("taskplan-backend");
    }

    @Test
    void maxAttemptsOutsideOneToTenIsRejected() throws IOException, InterruptedException {
        assertRejected("{\"title\":\"t\",\"spec\":\"s\",\"maxAttempts\":0}");
        assertRejected("{\"title\":\"t\",\"spec\":\"s\",\"maxAttempts\":11}");
    }

    @Test
    void notBeforeUtcTimestampIsAccepted() throws IOException, InterruptedException {
        String body = "{\"title\":\"t\",\"spec\":\"s\",\"notBefore\":\"2027-01-15T09:30:00Z\"}";
        HttpResponse<String> created = send("POST", TASKS, JSON_TYPE, null, body);
        assertThat(created.statusCode()).isEqualTo(201);
        assertThat(JSON.readTree(created.body()).get("notBefore").stringValue()).isEqualTo("2027-01-15T09:30:00Z");
    }

    @Test
    void notBeforeNotUtcTimestampIsRejected() throws IOException, InterruptedException {
        assertRejected("{\"title\":\"t\",\"spec\":\"s\",\"notBefore\":\"2027-01-15 09:30\"}");
        assertRejected("{\"title\":\"t\",\"spec\":\"s\",\"notBefore\":\"2027-01-15T09:30:00+02:00\"}");
    }

    @Test
    void notBeforeWithImpossibleDateIsRejected() throws IOException, InterruptedException {
        assertRejected("{\"title\":\"t\",\"spec\":\"s\",\"notBefore\":\"2026-13-45T10:00:00Z\"}");
        assertRejected("{\"title\":\"t\",\"spec\":\"s\",\"notBefore\":\"2027-02-30T10:00:00Z\"}");
    }

    @Test
    void patchToImpossibleNotBeforeIsRejected() throws IOException, InterruptedException {
        HttpResponse<String> created = send("POST", TASKS, JSON_TYPE, null, "{\"title\":\"t\",\"spec\":\"s\"}");
        String id = JSON.readTree(created.body()).get("id").stringValue();
        HttpResponse<String> patched = send(
                "PATCH",
                TASKS + "/" + id,
                "application/merge-patch+json",
                null,
                "{\"notBefore\":\"2026-13-45T10:00:00Z\"}");
        assertThat(patched.statusCode()).isEqualTo(422);
        assertThat(problemCode(patched)).isEqualTo("schema_violation");
    }

    @Test
    void timeoutOutOfRangeIsRejected() throws IOException, InterruptedException {
        assertRejected("{\"title\":\"t\",\"spec\":\"s\",\"timeout\":\"P99999999999D\"}");
    }

    @Test
    void invalidTimeoutIsRejected() throws IOException, InterruptedException {
        assertRejected("{\"title\":\"t\",\"spec\":\"s\",\"timeout\":\"thirty minutes\"}");
    }

    @Test
    void absolutePathInPathsIsRejected() throws IOException, InterruptedException {
        assertRejected("{\"title\":\"t\",\"spec\":\"s\",\"paths\":[\"/abs\"]}");
    }

    @Test
    void nonStringSelectorValueIsRejected() throws IOException, InterruptedException {
        assertRejected("{\"title\":\"t\",\"spec\":\"s\",\"workspaceSelector\":{\"gpu\":true}}");
    }

    @Test
    void printerColumnsAreServedByTheTypeResource() throws IOException, InterruptedException {
        HttpResponse<String> type = send("GET", "/api/v1/plans/root/type/task", null, null, null);
        assertThat(type.statusCode()).isEqualTo(200);
        JsonNode columns = JSON.readTree(type.body()).get("printerColumns");
        assertThat(columns).hasSize(7);
        String[] expected = {"ID", "TITLE", "STATUS", "PRIORITY", "KIND", "READY", "AGE"};
        for (int i = 0; i < expected.length; i++) {
            assertThat(columns.get(i).get("name").stringValue()).isEqualTo(expected[i]);
        }
    }

    private void assertRejected(String body) throws IOException, InterruptedException {
        HttpResponse<String> response = send("POST", TASKS, JSON_TYPE, null, body);
        assertThat(response.statusCode()).isEqualTo(422);
        assertThat(problemCode(response)).isEqualTo("schema_violation");
    }

    private static String fixture() throws IOException {
        try (InputStream in = TaskTypeTest.class.getResourceAsStream("/fixtures/task-prd-example.json")) {
            assertThat(in).isNotNull();
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }
}
