package org.taskplan.server.api;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.net.URLEncoder;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import tools.jackson.databind.JsonNode;

/** {@code q=} full-text search on a list: whole words, case-insensitive, AND of terms, with selectors, paging and comments. */
@SpringBootTest(webEnvironment = WebEnvironment.RANDOM_PORT)
class TextSearchEndpointTest extends HttpApiTest {

    private static final String PLAN = "tsearch";
    private static final String TASKS = "/api/v1/plans/" + PLAN + "/task";

    private static String fixtureA;
    private static String fixtureB;
    private static String fixtureC;

    /** Creates the fixtures once; the Spring context, and so the server, is shared with the other test classes. */
    private void ensureFixtures() throws IOException, InterruptedException {
        if (fixtureA != null) {
            return;
        }
        ensurePlan(PLAN);
        // A: the word "parser" in the title; B: in the spec, with "docs" in the title; C: only in a comment.
        fixtureA = createDay(PLAN, "task", "{\"title\":\"Fix the Parser\",\"spec\":\"handles quoted strings\"}");
        fixtureB = createDay(PLAN, "task", "{\"title\":\"Write docs\",\"spec\":\"explain PARSER options\"}");
        fixtureC = createDay(PLAN, "task", "{\"title\":\"Unrelated\",\"spec\":\"nothing here\"}");
        createDay(PLAN, "comment", "{\"task\":\"" + fixtureC + "\",\"body\":\"the parser crashes on tabs\"}");
    }

    private JsonNode list(String query) throws IOException, InterruptedException {
        HttpResponse<String> response = send("GET", TASKS + query, null, null, null);
        assertThat(response.statusCode()).as(query).isEqualTo(200);
        return JSON.readTree(response.body());
    }

    private List<String> titles(JsonNode page) {
        List<String> out = new ArrayList<>();
        for (JsonNode item : page.get("items")) {
            out.add(item.get("title").stringValue());
        }
        return out;
    }

    private static String enc(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    @Test
    void matchesWholeWordsCaseInsensitively() throws IOException, InterruptedException {
        ensureFixtures();
        assertThat(titles(list("?q=" + enc("parser")))).containsExactly("Fix the Parser", "Write docs");
        assertThat(titles(list("?q=" + enc("PaRsEr")))).containsExactly("Fix the Parser", "Write docs");
        // Whole tokens only: a prefix of a word does not match.
        assertThat(titles(list("?q=" + enc("pars")))).isEmpty();
    }

    @Test
    void termsAreAndedAcrossTheTextFields() throws IOException, InterruptedException {
        ensureFixtures();
        assertThat(titles(list("?q=" + enc("parser docs")))).containsExactly("Write docs");
        assertThat(titles(list("?q=" + enc("parser quoted")))).containsExactly("Fix the Parser");
        assertThat(titles(list("?q=" + enc("parser nothing")))).isEmpty();
    }

    @Test
    void commentBodiesCountOnlyWithIncludeComments() throws IOException, InterruptedException {
        ensureFixtures();
        assertThat(titles(list("?q=" + enc("tabs")))).isEmpty();
        assertThat(titles(list("?q=" + enc("parser") + "&include=comments")))
                .containsExactly("Fix the Parser", "Write docs", "Unrelated");
        assertThat(titles(list("?q=" + enc("tabs") + "&include=comments"))).containsExactly("Unrelated");
    }

    @Test
    void subtreeSearchAndAggregationCoverSubPlansAndTheirComments() throws IOException, InterruptedException {
        // Its own plans: the fixtures above are counted exactly by the other tests.
        String parent = "tsubtree";
        String child = parent + ".sub";
        ensurePlan(parent);
        ensurePlan(child);
        createDay(parent, "task", "{\"title\":\"Top\",\"spec\":\"parent plan\"}");
        String nested = createDay(child, "task", "{\"title\":\"Nested\",\"spec\":\"sub-plan\"}");
        createDay(child, "comment", "{\"task\":\"" + nested + "\",\"body\":\"segfault in the lexer\"}");
        String tasks = "/api/v1/plans/" + parent + "/task";

        String search = "?q=" + enc("segfault") + "&include=comments";
        assertThat(titles(get(tasks + search + "&subtree=true"))).containsExactly("Nested");
        assertThat(titles(get(tasks + search))).isEmpty();

        assertThat(count(get(tasks + "?aggregate=count&subtree=true"))).isEqualTo(2);
        assertThat(count(get(tasks + "?aggregate=count"))).isEqualTo(1);
        assertThat(count(get(tasks + search + "&aggregate=count&subtree=true"))).isEqualTo(1);
    }

    private JsonNode get(String path) throws IOException, InterruptedException {
        HttpResponse<String> response = send("GET", path, null, null, null);
        assertThat(response.statusCode()).as(path).isEqualTo(200);
        return JSON.readTree(response.body());
    }

    private static int count(JsonNode aggregation) {
        int total = 0;
        for (JsonNode group : aggregation.get("groups")) {
            total += group.get("count").intValue();
        }
        return total;
    }

    @Test
    void pagingAndTimeOrderApplyToSearchResults() throws IOException, InterruptedException {
        ensureFixtures();
        JsonNode first = list("?q=" + enc("parser") + "&limit=1");
        assertThat(titles(first)).containsExactly("Fix the Parser");
        assertThat(first.get("continue").isNull()).isFalse();
        String token = first.get("continue").stringValue();
        JsonNode second = list("?q=" + enc("parser") + "&limit=1&continue=" + token);
        assertThat(titles(second)).containsExactly("Write docs");
        assertThat(second.get("continue").isNull()).isTrue();
    }

    @Test
    void combinesWithSelectors() throws IOException, InterruptedException {
        ensureFixtures();
        assertThat(titles(list("?q=" + enc("parser") + "&fieldSelector=" + enc("id=" + fixtureB))))
                .containsExactly("Write docs");
    }

    @Test
    void rejectsAQueryWithoutWordsAndIncludeOnOtherTypes() throws IOException, InterruptedException {
        ensureFixtures();
        assertThat(send("GET", TASKS + "?q=" + enc("!!!"), null, null, null).statusCode())
                .isEqualTo(400);
        assertThat(send("GET", "/api/v1/plans/" + PLAN + "/comment?q=tabs&include=comments", null, null, null)
                        .statusCode())
                .isEqualTo(400);
    }
}
