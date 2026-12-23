package org.taskplan.server.api;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.net.http.HttpResponse;
import java.time.LocalDate;
import java.time.ZoneOffset;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import tools.jackson.databind.JsonNode;

/** {@code aggregate=count} on a list: counts by field, UTC time buckets, selectors, and the rejected forms. */
@SpringBootTest(webEnvironment = WebEnvironment.RANDOM_PORT)
class AggregationEndpointTest extends HttpApiTest {

    private static final String PLAN = "aggregate";
    private static final String TASKS = "/api/v1/plans/" + PLAN + "/task";

    private static boolean fixturesCreated;

    /** Three tasks: two started (priorities 1 and 2), one completed (priority 1). The plan is used by this class only. */
    private void ensureFixtures() throws IOException, InterruptedException {
        if (fixturesCreated) {
            return;
        }
        ensurePlan(PLAN);
        createDay(PLAN, "task", "{\"title\":\"A\",\"spec\":\"s\",\"status\":\"unstarted\",\"priority\":1}");
        createDay(PLAN, "task", "{\"title\":\"B\",\"spec\":\"s\",\"status\":\"unstarted\",\"priority\":2}");
        createDay(PLAN, "task", "{\"title\":\"C\",\"spec\":\"s\",\"status\":\"backlog\",\"priority\":1}");
        fixturesCreated = true;
    }

    private HttpResponse<String> aggregate(String query) throws IOException, InterruptedException {
        return send("GET", TASKS + "?inherit=false&aggregate=count" + query, null, null, null);
    }

    private JsonNode ok(String query) throws IOException, InterruptedException {
        HttpResponse<String> response = aggregate(query);
        assertThat(response.statusCode()).as(query).isEqualTo(200);
        return JSON.readTree(response.body());
    }

    /** The count of the group whose key equals the given single field value, or -1 when absent. */
    private static long countOf(JsonNode groups, String field, String value) {
        for (JsonNode group : groups) {
            JsonNode key = group.get("key");
            if (key.get(field) != null && value.equals(key.get(field).asString(null))) {
                return group.get("count").asLong();
            }
        }
        return -1;
    }

    @Test
    void countsByOneField() throws IOException, InterruptedException {
        ensureFixtures();
        JsonNode page = ok("&groupBy=status");
        assertThat(countOf(page.get("groups"), "status", "unstarted")).isEqualTo(2);
        assertThat(countOf(page.get("groups"), "status", "backlog")).isEqualTo(1);
        assertThat(page.get("groups")).hasSize(2);
        assertThat(page.get("version").asLong()).isPositive();
    }

    @Test
    void countsByTwoFieldsAndNoFieldAtAll() throws IOException, InterruptedException {
        ensureFixtures();
        JsonNode page = ok("&groupBy=status,priority");
        assertThat(page.get("groups")).hasSize(3);
        assertThat(ok("").get("groups")).hasSize(1);
        assertThat(ok("").get("groups").get(0).get("count").asLong()).isEqualTo(3);
    }

    @Test
    void selectorsApplyBeforeAggregation() throws IOException, InterruptedException {
        ensureFixtures();
        JsonNode page = ok("&fieldSelector=status%3Dunstarted&groupBy=priority");
        assertThat(page.get("groups")).hasSize(2);
        assertThat(countOf(page.get("groups"), "priority", "1")).isEqualTo(1);
        assertThat(countOf(page.get("groups"), "priority", "2")).isEqualTo(1);
    }

    @Test
    void bucketsByDayInUtc() throws IOException, InterruptedException {
        ensureFixtures();
        String today = LocalDate.now(ZoneOffset.UTC).toString();
        JsonNode page = ok("&groupBy=status&bucket=day&timeField=createdTime");
        assertThat(page.has("groups")).isFalse();
        long total = 0;
        for (JsonNode bucket : page.get("buckets")) {
            assertThat(bucket.get("time").asString()).isEqualTo(today);
            total += bucket.get("count").asLong();
        }
        assertThat(total).isEqualTo(3);
    }

    @Test
    void fromAndToRestrictTheTimeRange() throws IOException, InterruptedException {
        ensureFixtures();
        assertThat(ok("&groupBy=status&from=2000-01-01&to=2000-01-02").get("groups"))
                .isEmpty();
        String tomorrow = LocalDate.now(ZoneOffset.UTC).plusDays(1).toString();
        assertThat(ok("&from=2000-01-01&to=" + tomorrow)
                        .get("groups")
                        .get(0)
                        .get("count")
                        .asLong())
                .isEqualTo(3);
    }

    @Test
    void rejectsWhatV1DoesNotDo() throws IOException, InterruptedException {
        ensureFixtures();
        // A field that is not declared indexed (title is a text field).
        assertThat(aggregate("&groupBy=title").statusCode()).isEqualTo(400);
        // Only count exists in v1.
        assertThat(send("GET", TASKS + "?inherit=false&aggregate=sum&groupBy=status", null, null, null)
                        .statusCode())
                .isEqualTo(400);
        // At most two groupBy fields.
        assertThat(aggregate("&groupBy=status,priority,kind").statusCode()).isEqualTo(400);
        // Unknown bucket width.
        assertThat(aggregate("&bucket=fortnight").statusCode()).isEqualTo(400);
        // Time bucket on a field that is not a time.
        assertThat(aggregate("&bucket=day&timeField=status").statusCode()).isEqualTo(400);
        // Aggregation parameters without aggregate, and paging with aggregate.
        assertThat(send("GET", TASKS + "?inherit=false&groupBy=status", null, null, null)
                        .statusCode())
                .isEqualTo(400);
        assertThat(aggregate("&groupBy=status&continue=abc").statusCode()).isEqualTo(400);
    }

    @Test
    void hourBucketsAreAccepted() throws IOException, InterruptedException {
        ensureFixtures();
        assertThat(ok("&groupBy=priority&bucket=hour").get("buckets")).isNotEmpty();
    }
}
