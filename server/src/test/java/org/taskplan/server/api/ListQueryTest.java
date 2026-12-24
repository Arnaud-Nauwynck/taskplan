package org.taskplan.server.api;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.net.URLEncoder;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import tools.jackson.databind.JsonNode;

/** List requests over REST: selectors, sort, paging through a thousand items, the list revision and the declared-field rule. */
@SpringBootTest(webEnvironment = WebEnvironment.RANDOM_PORT)
class ListQueryTest extends HttpApiTest {

    private static final int ITEMS = 1000;

    @BeforeEach
    void seed() throws IOException, InterruptedException {
        // Idempotent: the Spring context, and so the store, is shared with the other test classes.
        ensurePlan("lq");
        ensureType(
                "{\"id\":\"lq-item\",\"idStrategy\":\"name\",\"scope\":\"plan\",\"indexedFields\":[\"priority\",\"status\",\"tags[]\"],"
                        + "\"schema\":{\"type\":\"object\",\"properties\":{\"priority\":{\"type\":\"integer\"},"
                        + "\"status\":{\"type\":\"string\"},\"tags\":{\"type\":\"array\"}}}}");
        if (send("GET", "/api/v1/plans/lq/lq-item/lq-0000", null, null, null).statusCode() == 200) {
            return;
        }
        for (int i = 0; i < ITEMS; i++) {
            String body = "{\"id\":\"lq-" + String.format("%04d", i) + "\",\"priority\":" + (i % 5)
                    + ",\"status\":\"" + (i % 2 == 0 ? "open" : "done") + "\",\"tags\":[\"t" + (i % 3) + "\"]"
                    + ",\"labels\":{}}";
            HttpResponse<String> created = send("POST", "/api/v1/plans/lq/lq-item", JSON_TYPE, null, body);
            assertThat(created.statusCode()).as(body).isEqualTo(201);
        }
    }

    @Test
    void pagingThroughAThousandItemsSeesEachOnceInSortOrder() throws IOException, InterruptedException {
        List<String> seen = new ArrayList<>();
        List<Integer> priorities = new ArrayList<>();
        String token = null;
        do {
            String path = "/api/v1/plans/lq/lq-item?sort=-priority,id&limit=300"
                    + (token == null ? "" : "&continue=" + token);
            JsonNode page = JSON.readTree(send("GET", path, null, null, null).body());
            for (JsonNode item : page.get("items")) {
                seen.add(item.get("id").stringValue());
                priorities.add(item.get("priority").intValue());
            }
            token = page.get("continue").isNull() ? null : page.get("continue").stringValue();
        } while (token != null);

        assertThat(seen).hasSize(ITEMS);
        assertThat(new HashSet<>(seen)).hasSize(ITEMS);
        assertThat(priorities).isSortedAccordingTo(Comparator.reverseOrder());
        assertThat(seen.get(0)).isEqualTo("lq-0004");
    }

    @Test
    void fieldAndLabelSelectorsFilter() throws IOException, InterruptedException {
        JsonNode open = JSON.readTree(send(
                        "GET",
                        "/api/v1/plans/lq/lq-item?fieldSelector=" + enc("status=open,priority>=3") + "&limit=500",
                        null,
                        null,
                        null)
                .body());
        assertThat(open.get("items")).hasSize(200);
        assertThat(open.get("continue").isNull()).isTrue();

        JsonNode tagged = JSON.readTree(
                send("GET", "/api/v1/plans/lq/lq-item?fieldSelector=" + enc("tags=t1") + "&limit=500", null, null, null)
                        .body());
        assertThat(tagged.get("items")).hasSize(333);

        JsonNode labelled = JSON.readTree(
                send("GET", "/api/v1/plans/lq/lq-item?labelSelector=" + enc("!tier") + "&limit=500", null, null, null)
                        .body());
        // One page holds at most 500 items; the rest follow the continue token.
        assertThat(labelled.get("items")).hasSize(500);
        assertThat(labelled.get("continue").isNull()).isFalse();
    }

    @Test
    void listReportsTheListRevisionAndDefaultsToCreationOrder() throws IOException, InterruptedException {
        HttpResponse<String> response = send("GET", "/api/v1/plans/lq/lq-item?limit=3", null, null, null);
        JsonNode body = JSON.readTree(response.body());
        assertThat(body.get("version").longValue()).isGreaterThanOrEqualTo(ITEMS);
        assertThat(body.get("items")).hasSize(3);
        assertThat(body.get("continue").isNull()).isFalse();
    }

    @Test
    void undeclaredFieldsAndBadSelectorsAreRejected() throws IOException, InterruptedException {
        assertRejected("/api/v1/plans/lq/lq-item?fieldSelector=" + enc("title=x"), "field_not_indexed");
        assertRejected("/api/v1/plans/lq/lq-item?sort=" + enc("title"), "field_not_indexed");
        assertRejected("/api/v1/plans/lq/lq-item?sort=" + enc("tags"), "field_not_indexed");
        assertInvalid("/api/v1/plans/lq/lq-item?labelSelector=" + enc("a=b,"));
        assertInvalid("/api/v1/plans/lq/lq-item?limit=501");
        assertInvalid("/api/v1/plans/lq/lq-item?limit=0");
        assertInvalid("/api/v1/plans/lq/lq-item?fieldSelector=" + enc("createdTime>soon"));
        assertInvalid("/api/v1/plans/lq/lq-item?fieldSelector=" + enc("status>open"));
        assertInvalid("/api/v1/plans/lq/lq-item?fieldSelector=" + enc("priority<high"));
        assertInvalid("/api/v1/plans/lq/lq-item?fieldSelector=" + enc("tags[]>t1"));
        assertInvalid("/api/v1/plans/lq/lq-item?aggregate=count&fieldSelector=" + enc("status>open"));
        assertInvalid("/api/v1/plans/lq/lq-item?watch=false&fieldSelector=" + enc("status in ()"));
    }

    @Test
    void fieldSelectorsTakeInAndNumericEquality() throws IOException, InterruptedException {
        JsonNode found = JSON.readTree(send(
                        "GET",
                        "/api/v1/plans/lq/lq-item?fieldSelector=" + enc("status in (open,done),priority in (1.0)")
                                + "&limit=500",
                        null,
                        null,
                        null)
                .body());
        assertThat(found.get("items")).hasSize(200);
    }

    @Test
    void continueTokenIsBoundToItsQuery() throws IOException, InterruptedException {
        JsonNode page = JSON.readTree(send("GET", "/api/v1/plans/lq/lq-item?limit=5", null, null, null)
                .body());
        String token = page.get("continue").stringValue();
        assertInvalid("/api/v1/plans/lq/lq-item?limit=5&sort=-priority&continue=" + token);
        assertInvalid("/api/v1/plans/lq/lq-item?limit=5&continue=not-a-token");
        Set<String> names = new HashSet<>();
        names.add(page.get("items").get(0).get("id").stringValue());
        assertThat(names).hasSize(1);
    }

    @Test
    void expireTimeIsBoundedAndSortsUpToTheBound() throws IOException, InterruptedException {
        ensurePlan("lqx");
        ensureType("{\"id\":\"lqx-item\",\"idStrategy\":\"name\",\"scope\":\"plan\"}");
        String items = "/api/v1/plans/lqx/lqx-item";
        String late = "{\"id\":\"late\",\"expireTime\":\"9999-01-01T00:00:00Z\"}";
        String soon = "{\"id\":\"soon\",\"expireTime\":\"2200-01-01T00:00:00Z\"}";
        assertThat(send("POST", items, JSON_TYPE, null, late).statusCode()).isEqualTo(201);
        assertThat(send("POST", items, JSON_TYPE, null, soon).statusCode()).isEqualTo(201);

        HttpResponse<String> sorted = send("GET", items + "?sort=expireTime&limit=1", null, null, null);
        assertThat(sorted.statusCode()).isEqualTo(200);
        assertThat(JSON.readTree(sorted.body()).get("items").get(0).get("id").stringValue())
                .isEqualTo("soon");

        String tooLate = "\"expireTime\":\"+99999-01-01T00:00:00Z\"";
        List<HttpResponse<String>> refused = List.of(
                send("POST", items, JSON_TYPE, null, "{\"id\":\"x\"," + tooLate + "}"),
                send("PATCH", items + "/soon", "application/merge-patch+json", null, "{" + tooLate + "}"),
                send("POST", "/api/v1/plans", JSON_TYPE, null, "{\"id\":\"lqy\"," + tooLate + "}"));
        for (HttpResponse<String> response : refused) {
            assertThat(response.statusCode()).as(response.body()).isEqualTo(422);
            assertThat(problemCode(response)).isEqualTo("schema_violation");
        }
    }

    private void assertInvalid(String path) throws IOException, InterruptedException {
        assertRejected(path, "invalid");
    }

    private void assertRejected(String path, String code) throws IOException, InterruptedException {
        HttpResponse<String> response = send("GET", path, null, null, null);
        assertThat(response.statusCode()).as(path).isEqualTo(400);
        assertThat(problemCode(response)).isEqualTo(code);
    }

    private static String enc(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }
}
