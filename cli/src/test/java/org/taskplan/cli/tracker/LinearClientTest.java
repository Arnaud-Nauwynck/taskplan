package org.taskplan.cli.tracker;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.taskplan.client.Json;
import tools.jackson.databind.JsonNode;

/** Paging, GraphQL errors and rate-limit retries of the Linear client, against a scripted transport (no network). */
class LinearClientTest {

    /** Answers the requests in order; records every request body and every wait. */
    private static final class Script implements LinearClient.Transport, LinearClient.Sleeper {
        private final Deque<LinearClient.Response> answers = new ArrayDeque<>();
        final List<String> bodies = new ArrayList<>();
        final List<Duration> waits = new ArrayList<>();

        Script answer(LinearClient.Response... responses) {
            answers.addAll(List.of(responses));
            return this;
        }

        @Override
        public LinearClient.Response post(String body) {
            bodies.add(body);
            if (answers.isEmpty()) {
                throw new AssertionError("unexpected request " + body);
            }
            return answers.poll();
        }

        @Override
        public void sleep(Duration duration) {
            waits.add(duration);
        }
    }

    private static LinearClient.Response ok(String data) {
        return new LinearClient.Response(200, null, "{\"data\":" + data + "}");
    }

    private static JsonNode body(String json) throws IOException {
        return Json.mapper().readTree(json);
    }

    @Test
    void requestBodyCarriesQueryAndVariables() throws IOException {
        JsonNode request = body(LinearClient.requestBody(LinearClient.ISSUES_QUERY, "ENG", null));

        assertThat(request.get("query").asString()).contains("issues(");
        assertThat(request.get("variables").get("team").asString()).isEqualTo("ENG");
        assertThat(request.get("variables").get("after").isNull()).isTrue();
    }

    @Test
    void issuesFollowTheCursorUntilNoNextPage() throws Exception {
        Script script = new Script()
                .answer(
                        ok(
                                "{\"issues\":{\"pageInfo\":{\"hasNextPage\":true,\"endCursor\":\"c1\"},\"nodes\":[{\"identifier\":\"ENG-1\"}]}}"),
                        ok(
                                "{\"issues\":{\"pageInfo\":{\"hasNextPage\":false,\"endCursor\":null},\"nodes\":[{\"identifier\":\"ENG-2\"}]}}"));

        List<JsonNode> issues = new LinearClient(script, script).issues("ENG");

        assertThat(issues).extracting(i -> i.get("identifier").asString()).containsExactly("ENG-1", "ENG-2");
        assertThat(body(script.bodies.get(1)).get("variables").get("after").asString())
                .isEqualTo("c1");
    }

    @Test
    void bundleAddsEveryCommentPage() throws Exception {
        Script script = new Script()
                .answer(
                        ok(
                                "{\"issue\":{\"comments\":{\"pageInfo\":{\"hasNextPage\":true,\"endCursor\":\"k1\"},"
                                        + "\"nodes\":[{\"body\":\"one\",\"createdAt\":\"2026-01-01T00:00:00.000Z\",\"user\":{\"name\":\"A\"}}]}}}"),
                        ok(
                                "{\"issue\":{\"comments\":{\"pageInfo\":{\"hasNextPage\":false,\"endCursor\":null},"
                                        + "\"nodes\":[{\"body\":\"two\",\"createdAt\":\"2026-01-02T00:00:00.000Z\",\"user\":{\"name\":\"B\"}}]}}}"));
        JsonNode issue = body("{\"id\":\"id-1\",\"identifier\":\"ENG-1\",\"title\":\"t\"}");

        JsonNode bundle = new LinearClient(script, script).bundle(issue);

        assertThat(bundle.get("issue").get("identifier").asString()).isEqualTo("ENG-1");
        assertThat(bundle.get("issue").get("comments").get("nodes")).hasSize(2);
        assertThat(body(script.bodies.get(0)).get("variables").get("id").asString())
                .isEqualTo("id-1");
    }

    @Test
    void graphQlErrorsFailTheRequest() {
        Script script =
                new Script().answer(new LinearClient.Response(200, null, "{\"errors\":[{\"message\":\"no team\"}]}"));

        assertThatThrownBy(() -> new LinearClient(script, script).issues("NOPE"))
                .isInstanceOf(LinearClient.LinearException.class)
                .hasMessageContaining("no team");
    }

    @Test
    void httpErrorFailsTheRequest() {
        Script script = new Script().answer(new LinearClient.Response(401, null, "unauthorized"));

        assertThatThrownBy(() -> new LinearClient(script, script).issues("ENG"))
                .isInstanceOf(LinearClient.LinearException.class)
                .hasMessageContaining("401");
    }

    @Test
    void rateLimitWaitsForRetryAfterThenSucceeds() throws Exception {
        Script script = new Script()
                .answer(
                        new LinearClient.Response(429, "5", ""),
                        ok("{\"issues\":{\"pageInfo\":{\"hasNextPage\":false,\"endCursor\":null},\"nodes\":[]}}"));

        assertThat(new LinearClient(script, script).issues("ENG")).isEmpty();
        assertThat(script.waits).containsExactly(Duration.ofSeconds(5));
    }

    @Test
    void rateLimitThatDoesNotClearFailsAfterRetries() {
        Script script = new Script()
                .answer(
                        new LinearClient.Response(429, null, ""),
                        new LinearClient.Response(429, null, ""),
                        new LinearClient.Response(429, null, ""),
                        new LinearClient.Response(429, null, ""));

        assertThatThrownBy(() -> new LinearClient(script, script).issues("ENG"))
                .isInstanceOf(LinearClient.LinearException.class)
                .hasMessageContaining("rate limited");
        assertThat(script.waits).hasSize(LinearClient.MAX_RATE_LIMIT_RETRIES);
    }
}
