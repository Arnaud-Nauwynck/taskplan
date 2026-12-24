package org.taskplan.server.api;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.net.http.HttpResponse;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import tools.jackson.databind.JsonNode;

/** The {@code code} of a second claim on a live lease (PRD.md, Built-in type: lease, Acquire). */
@SpringBootTest(webEnvironment = WebEnvironment.RANDOM_PORT)
class ClaimConflictCodesTest extends HttpApiTest {

    private static final String PLAN = "claim-codes";

    private HttpResponse<String> claim(String id, String resourceType) throws IOException, InterruptedException {
        return send(
                "POST",
                "/api/v1/plans/" + PLAN + "/lease",
                JSON_TYPE,
                null,
                "{\"id\":\"" + id + "\",\"resourceType\":\"" + resourceType + "\",\"ttl\":\"PT10M\"}");
    }

    private static String code(HttpResponse<String> response) {
        JsonNode body = JSON.readTree(response.body());
        return body.get("code").stringValue();
    }

    @Test
    void secondClaimOfATaskAlreadyExists() throws IOException, InterruptedException {
        ensurePlan(PLAN);
        String task = createDay(PLAN, "task", "{\"title\":\"t\",\"spec\":\"s\"}");
        assertThat(claim(task, "task").statusCode()).isEqualTo(201);

        HttpResponse<String> second = claim(task, "task");

        assertThat(second.statusCode()).as(second.body()).isEqualTo(409);
        assertThat(code(second)).isEqualTo("already_exists");
    }

    @Test
    void secondClaimOfAnotherLeaseAlreadyExists() throws IOException, InterruptedException {
        ensurePlan(PLAN);
        assertThat(claim("operator.claim-codes", "operator").statusCode()).isEqualTo(201);

        HttpResponse<String> second = claim("operator.claim-codes", "operator");

        assertThat(second.statusCode()).as(second.body()).isEqualTo(409);
        assertThat(code(second)).isEqualTo("already_exists");
    }
}
