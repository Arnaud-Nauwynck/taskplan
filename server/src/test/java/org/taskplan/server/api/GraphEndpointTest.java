package org.taskplan.server.api;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import tools.jackson.databind.JsonNode;

/**
 * {@code GET /plans/{plan}/graph} (PRD.md, UI: DAG view) over HTTP. The graph is read from the ready operator's index, which is
 * fed asynchronously, so the first read waits until the new edge has been indexed.
 */
@SpringBootTest(webEnvironment = WebEnvironment.RANDOM_PORT)
class GraphEndpointTest extends HttpApiTest {

    private static final String PLAN = "root";

    private String a;
    private String b;

    @BeforeEach
    void setUp() throws IOException, InterruptedException {
        a = createDay(PLAN, "task", "{\"title\":\"first\",\"spec\":\"s\"}");
        b = createDay(PLAN, "task", "{\"title\":\"second\",\"spec\":\"s\",\"blockedBy\":[\"" + a + "\"]}");
    }

    private HttpResponse<String> graph(String query) throws IOException, InterruptedException {
        return send("GET", "/api/v1/plans/" + PLAN + "/graph" + query, null, null, null);
    }

    /** The graph from {@code a} going down, once {@code b} appears in it (the index is fed asynchronously). */
    private JsonNode indexedGraphFromA() throws IOException, InterruptedException {
        Instant deadline = Instant.now().plus(Duration.ofSeconds(10));
        JsonNode doc = null;
        while (Instant.now().isBefore(deadline)) {
            HttpResponse<String> response = graph("?root=" + a + "&direction=down");
            assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
            doc = JSON.readTree(response.body());
            if (doc.get("nodes").size() == 2) {
                return doc;
            }
            Thread.sleep(50);
        }
        return doc;
    }

    @Test
    void walkFromRootListsNodesAndBlocksEdges() throws IOException, InterruptedException {
        JsonNode doc = indexedGraphFromA();
        assertThat(doc.get("root").stringValue()).isEqualTo(a);
        assertThat(doc.get("truncated").asBoolean()).isFalse();
        assertThat(doc.get("nodes")).hasSize(2);

        JsonNode first = doc.get("nodes").get(0);
        assertThat(first.get("id").stringValue()).isEqualTo(a);
        assertThat(first.get("title").stringValue()).isEqualTo("first");
        assertThat(first.get("plan").stringValue()).isEqualTo(PLAN);
        assertThat(first.get("ready").asBoolean()).isTrue();
        assertThat(first.get("claimed").isNull()).isTrue();

        JsonNode edges = doc.get("edges");
        assertThat(edges).hasSize(1);
        assertThat(edges.get(0).get("from").stringValue()).isEqualTo(a);
        assertThat(edges.get(0).get("to").stringValue()).isEqualTo(b);
        assertThat(edges.get(0).get("kind").stringValue()).isEqualTo("blocks");
    }

    @Test
    void containerGraphListsThePlan() throws IOException, InterruptedException {
        indexedGraphFromA();
        JsonNode doc = JSON.readTree(graph("").body());
        assertThat(doc.get("root").isNull()).isTrue();
        assertThat(doc.get("nodes").size()).isGreaterThanOrEqualTo(2);
    }

    @Test
    void unknownDirectionIsRejected() throws IOException, InterruptedException {
        HttpResponse<String> response = graph("?direction=sideways");
        assertThat(response.statusCode()).isEqualTo(400);
    }

    @Test
    void unknownRootIsNotFound() throws IOException, InterruptedException {
        HttpResponse<String> response = graph("?root=2099-01-01:999");
        assertThat(response.statusCode()).isEqualTo(404);
    }
}
