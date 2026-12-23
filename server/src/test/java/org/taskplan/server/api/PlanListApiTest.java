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

/** {@code GET /api/v1/plans}: the plan list the UI plan selector reads, one page at a time, ordered by id. */
@SpringBootTest(webEnvironment = WebEnvironment.RANDOM_PORT)
class PlanListApiTest extends HttpApiTest {

    @BeforeEach
    void seed() throws IOException, InterruptedException {
        // Idempotent: the Spring context, and so the store, is shared with other test classes.
        ensurePlan("plist");
        ensurePlan("plist.a");
        ensurePlan("plist.b");
    }

    @Test
    void listsEveryPlanOrderedByIdWithTheListEnvelope() throws IOException, InterruptedException {
        HttpResponse<String> response = send("GET", "/api/v1/plans?limit=500", null, null, null);
        assertThat(response.statusCode()).isEqualTo(200);
        JsonNode body = JSON.readTree(response.body());
        assertThat(body.get("version").asLong()).isPositive();
        assertThat(body.get("continue").isNull()).isTrue();

        List<String> ids = ids(body);
        assertThat(ids).contains("plist", "plist.a", "plist.b");
        assertThat(ids).isSorted();
    }

    @Test
    void pagesThroughAllPlansWithContinueToken() throws IOException, InterruptedException {
        List<String> all = new ArrayList<>();
        String token = null;
        do {
            String path = "/api/v1/plans?limit=1" + (token == null ? "" : "&continue=" + token);
            JsonNode body = JSON.readTree(send("GET", path, null, null, null).body());
            assertThat(body.get("items").size()).isLessThanOrEqualTo(1);
            all.addAll(ids(body));
            token = body.get("continue").isNull() ? null : body.get("continue").stringValue();
        } while (token != null);

        assertThat(all).contains("plist", "plist.a", "plist.b");
        assertThat(all).doesNotHaveDuplicates();
        assertThat(all).isSorted();
    }

    @Test
    void rejectsAPageSizeOutOfRange() throws IOException, InterruptedException {
        HttpResponse<String> response = send("GET", "/api/v1/plans?limit=0", null, null, null);
        assertThat(response.statusCode()).isEqualTo(400);
    }

    private static List<String> ids(JsonNode body) {
        List<String> ids = new ArrayList<>();
        for (JsonNode item : body.get("items")) {
            ids.add(item.get("id").stringValue());
        }
        return ids;
    }
}
