package org.taskplan.cli.cmd;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/** Paging, rate-limit retries and errors of the Jira client, against a scripted transport (no network). */
class JiraClientTest {

    private static final String BASE = "https://example.atlassian.net";

    /** Answers each URL from a queue of responses; records every URL asked and every wait. */
    private static final class Script implements JiraClient.Transport, JiraClient.Sleeper {
        private final Map<String, List<JiraClient.Response>> answers = new HashMap<>();
        final List<String> urls = new ArrayList<>();
        final List<Duration> waits = new ArrayList<>();

        void answer(String prefix, JiraClient.Response... responses) {
            answers.put(prefix, new ArrayList<>(List.of(responses)));
        }

        @Override
        public JiraClient.Response get(String url) {
            urls.add(url);
            // The longest matching prefix wins, so a page URL is not answered by the entry of the first page.
            String best = null;
            for (String prefix : answers.keySet()) {
                if (url.startsWith(prefix) && (best == null || prefix.length() > best.length())) {
                    best = prefix;
                }
            }
            if (best == null) {
                throw new AssertionError("unexpected " + url);
            }
            List<JiraClient.Response> queue = answers.get(best);
            return queue.size() > 1 ? queue.remove(0) : queue.get(0);
        }

        @Override
        public void sleep(Duration duration) {
            waits.add(duration);
        }
    }

    private static JiraClient.Response ok(String body) {
        return new JiraClient.Response(200, null, body);
    }

    @Test
    void searchFollowsNextPageTokenUntilIsLast() throws Exception {
        Script script = new Script();
        script.answer(
                BASE + "/rest/api/3/search/jql?jql=project%3DPROJ&",
                ok("{\"issues\":[{\"key\":\"PROJ-1\"}],\"nextPageToken\":\"t2\",\"isLast\":false}"));
        script.answer(
                BASE + "/rest/api/3/search/jql?jql=project%3DPROJ&fields=*all&maxResults=100&nextPageToken=t2",
                ok("{\"issues\":[{\"key\":\"PROJ-2\"}],\"isLast\":true}"));
        JiraClient client = new JiraClient(BASE, script, script);

        List<JsonNode> issues = client.search("project=PROJ");

        assertThat(issues.stream().map(i -> i.get("key").asString())).containsExactly("PROJ-1", "PROJ-2");
        assertThat(script.urls).hasSize(2);
        assertThat(script.urls.get(0))
                .isEqualTo(BASE + "/rest/api/3/search/jql?jql=project%3DPROJ&fields=*all&maxResults=100");
    }

    @Test
    void commentsArePagedByStartAt() throws Exception {
        Script script = new Script();
        script.answer(
                BASE + "/rest/api/3/issue/PROJ-1/comment?startAt=0",
                ok("{\"startAt\":0,\"total\":3,\"comments\":[{\"id\":\"1\"},{\"id\":\"2\"}]}"));
        script.answer(
                BASE + "/rest/api/3/issue/PROJ-1/comment?startAt=2",
                ok("{\"startAt\":2,\"total\":3,\"comments\":[{\"id\":\"3\"}]}"));
        JiraClient client = new JiraClient(BASE, script, script);

        List<JsonNode> comments = client.comments("PROJ-1");

        assertThat(comments.stream().map(c -> c.get("id").asString())).containsExactly("1", "2", "3");
        assertThat(script.urls).hasSize(2);
    }

    @Test
    void serverSearchPagesByStartAtUntilTotal() throws Exception {
        Script script = new Script();
        script.answer(
                BASE + "/rest/api/2/search?jql=project%3DPROJ&fields=*all&startAt=0",
                ok("{\"startAt\":0,\"total\":3,\"issues\":[{\"key\":\"PROJ-1\"},{\"key\":\"PROJ-2\"}]}"));
        script.answer(
                BASE + "/rest/api/2/search?jql=project%3DPROJ&fields=*all&startAt=2",
                ok("{\"startAt\":2,\"total\":3,\"issues\":[{\"key\":\"PROJ-3\"}]}"));
        JiraClient client = new JiraClient(BASE, JiraClient.Deployment.SERVER, script, script);

        List<JsonNode> issues = client.search("project=PROJ");

        assertThat(issues.stream().map(i -> i.get("key").asString())).containsExactly("PROJ-1", "PROJ-2", "PROJ-3");
        assertThat(script.urls).hasSize(2);
    }

    @Test
    void serverCommentsUseRestV2() throws Exception {
        Script script = new Script();
        script.answer(
                BASE + "/rest/api/2/issue/PROJ-1/comment?startAt=0",
                ok("{\"startAt\":0,\"total\":1,\"comments\":[{\"id\":\"1\",\"body\":\"h1. wiki\"}]}"));
        JiraClient client = new JiraClient(BASE, JiraClient.Deployment.SERVER, script, script);

        assertThat(client.comments("PROJ-1").get(0).get("body").asString()).isEqualTo("h1. wiki");
    }

    @Test
    void rateLimitIsRetriedAfterRetryAfter() throws Exception {
        Script script = new Script();
        script.answer(
                BASE + "/rest/api/3/search/jql",
                new JiraClient.Response(429, "3", "slow down"),
                ok("{\"issues\":[],\"isLast\":true}"));
        JiraClient client = new JiraClient(BASE, script, script);

        assertThat(client.search("project=PROJ")).isEmpty();
        assertThat(script.waits).containsExactly(Duration.ofSeconds(3));
    }

    @Test
    void rateLimitThatDoesNotClearFails() {
        Script script = new Script();
        script.answer(BASE + "/rest/api/3/search/jql", new JiraClient.Response(429, null, "slow down"));
        JiraClient client = new JiraClient(BASE, script, script);

        assertThatThrownBy(() -> client.search("project=PROJ"))
                .isInstanceOf(JiraClient.JiraException.class)
                .hasMessageContaining("still rate limited");
        assertThat(script.waits).hasSize(JiraClient.MAX_RATE_LIMIT_RETRIES);
    }

    @Test
    void httpErrorIsReportedWithStatusAndBody() {
        Script script = new Script();
        script.answer(BASE + "/rest/api/3/search/jql", new JiraClient.Response(401, null, "Unauthorized"));
        JiraClient client = new JiraClient(BASE, script, script);

        assertThatThrownBy(() -> client.search("project=PROJ"))
                .isInstanceOf(IOException.class)
                .hasMessageContaining("answered 401: Unauthorized");
    }

    @Test
    void waitForDefaultsWithoutRetryAfter() {
        assertThat(JiraClient.waitFor(new JiraClient.Response(429, null, ""))).isEqualTo(JiraClient.DEFAULT_WAIT);
        assertThat(JiraClient.waitFor(new JiraClient.Response(429, "0", ""))).isEqualTo(Duration.ofSeconds(1));
    }

    @Test
    void siteIsTakenFromSelfLink() {
        assertThat(JiraImport.siteOf("https://example.atlassian.net/rest/api/3/issue/10001"))
                .isEqualTo("https://example.atlassian.net");
        assertThat(JiraImport.siteOf("not a link")).isEmpty();
    }
}
