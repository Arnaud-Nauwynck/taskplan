package org.taskplan.cli.tracker;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.taskplan.client.Json;
import tools.jackson.databind.JsonNode;

/** Pagination, rate limits and the bundle shape, against a scripted transport (no network). */
class GitHubClientTest {

    private static final long NOW = 1_000_000L;

    /** Answers from a script per URL, in order; records every requested URL and every sleep. */
    private static final class Script implements GitHubClient.Transport, GitHubClient.Sleeper {
        final Map<String, List<GitHubClient.Response>> answers = new HashMap<>();
        final List<String> requested = new ArrayList<>();
        final List<Duration> sleeps = new ArrayList<>();

        void answer(String url, GitHubClient.Response... responses) {
            answers.put(url, new ArrayList<>(List.of(responses)));
        }

        @Override
        public GitHubClient.Response get(String url) {
            requested.add(url);
            List<GitHubClient.Response> queue = answers.get(url);
            if (queue == null || queue.isEmpty()) {
                throw new AssertionError("unexpected request " + url);
            }
            return queue.size() == 1 ? queue.get(0) : queue.remove(0);
        }

        @Override
        public void sleep(Duration duration) {
            sleeps.add(duration);
        }

        GitHubClient client() {
            return new GitHubClient(this, this, NOW);
        }
    }

    private static GitHubClient.Response ok(String body, String link) {
        Map<String, String> headers = link == null ? Map.of() : Map.of("link", link);
        return new GitHubClient.Response(200, headers, body);
    }

    private static GitHubClient.Response status(int code, Map<String, String> headers) {
        return new GitHubClient.Response(code, headers, "{\"message\":\"nope\"}");
    }

    @Test
    void nextLinkIsTheRelNextUrl() {
        String link = "<https://api.example/x?page=2>; rel=\"next\", <https://api.example/x?page=5>; rel=\"last\"";

        assertThat(GitHubClient.nextLink(link)).contains("https://api.example/x?page=2");
        assertThat(GitHubClient.nextLink("<https://api.example/x?page=5>; rel=\"last\""))
                .isEmpty();
        assertThat(GitHubClient.nextLink(null)).isEmpty();
    }

    @Test
    void listCollectsEveryPageAndFollowsTheLinkHeader() throws Exception {
        Script script = new Script();
        script.answer("first", ok("[{\"number\":1}]", "<second>; rel=\"next\""));
        script.answer("second", ok("[{\"number\":2},{\"number\":3}]", null));

        List<JsonNode> items = script.client().list("first");

        assertThat(items).extracting(i -> i.get("number").asInt()).containsExactly(1, 2, 3);
        assertThat(script.requested).containsExactly("first", "second");
    }

    @Test
    void a429WaitsForRetryAfterThenRetries() throws Exception {
        Script script = new Script();
        script.answer("u", status(429, Map.of("retry-after", "7")), ok("[]", null));

        List<JsonNode> items = script.client().list("u");

        assertThat(items).isEmpty();
        assertThat(script.sleeps).containsExactly(Duration.ofSeconds(7));
        assertThat(script.requested).containsExactly("u", "u");
    }

    @Test
    void a403WithNoRemainingQuotaWaitsUntilTheReset() throws Exception {
        Script script = new Script();
        script.answer(
                "u",
                status(403, Map.of("x-ratelimit-remaining", "0", "x-ratelimit-reset", String.valueOf(NOW + 30))),
                ok("[{\"number\":9}]", null));

        List<JsonNode> items = script.client().list("u");

        assertThat(items).hasSize(1);
        assertThat(script.sleeps).containsExactly(Duration.ofSeconds(30));
    }

    @Test
    void aRateLimitThatNeverClearsFailsAfterTheRetries() {
        Script script = new Script();
        script.answer("u", status(429, Map.of("retry-after", "1")));

        assertThatThrownBy(() -> script.client().list("u"))
                .isInstanceOf(GitHubClient.GitHubException.class)
                .hasMessageContaining("still rate limited");
        assertThat(script.sleeps).hasSize(GitHubClient.MAX_RATE_LIMIT_RETRIES);
    }

    @Test
    void aWaitWithoutAHintIsTheDefaultAndAtLeastASecond() {
        GitHubClient client = new Script().client();

        assertThat(client.waitFor(status(429, Map.of()))).isEqualTo(GitHubClient.DEFAULT_WAIT);
        assertThat(client.waitFor(status(429, Map.of("retry-after", "0")))).isEqualTo(Duration.ofSeconds(1));
        assertThat(client.waitFor(status(429, Map.of("x-ratelimit-reset", String.valueOf(NOW - 5)))))
                .isEqualTo(Duration.ofSeconds(1));
    }

    @Test
    void anErrorStatusIsAFailureNotARateLimit() {
        Script script = new Script();
        script.answer("u", status(404, Map.of()));

        assertThatThrownBy(() -> script.client().list("u"))
                .isInstanceOf(GitHubClient.GitHubException.class)
                .hasMessageContaining("answered 404");
        assertThat(script.sleeps).isEmpty();
    }

    @Test
    void aBundleFetchesOnlyTheExtrasThatTheIssueSaysItHas() throws Exception {
        Script script = new Script();
        String comments = GitHubClient.commentsUrl("https://api.example", "octo/hello", 2);
        script.answer(comments, ok("[{\"body\":\"hi\"}]", null));
        JsonNode withComment = Json.mapper()
                .readTree("{\"number\":2,\"comments\":1,\"issue_dependencies_summary\":{\"blocked_by\":0}}");
        JsonNode bare = Json.mapper()
                .readTree("{\"number\":3,\"comments\":0,\"issue_dependencies_summary\":{\"blocked_by\":0}}");

        JsonNode bundle = script.client().bundle("https://api.example", "octo/hello", withComment);
        JsonNode bareBundle = script.client().bundle("https://api.example", "octo/hello", bare);

        assertThat(bundle.get("comments")).hasSize(1);
        assertThat(bundle.get("blockedBy")).isEmpty();
        assertThat(bareBundle.get("comments")).isEmpty();
        assertThat(script.requested).containsExactly(comments);
    }

    @Test
    void blockerAndIssueUrlsAreTheDocumentedEndpoints() {
        assertThat(GitHubClient.issuesUrl("https://api.github.com", "octo/hello"))
                .isEqualTo(
                        "https://api.github.com/repos/octo/hello/issues?state=all&sort=created&direction=asc&per_page=100");
        assertThat(GitHubClient.blockedByUrl("https://api.github.com", "octo/hello", 7))
                .isEqualTo("https://api.github.com/repos/octo/hello/issues/7/dependencies/blocked_by?per_page=100");
    }
}
