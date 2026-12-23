package org.taskplan.cli.importer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;
import org.taskplan.client.Json;
import tools.jackson.databind.JsonNode;

/**
 * The Jira mapping against a recorded set of bundles ({@code test/resources/jira/bundles-proj.jsonl}: an epic, a story with
 * every relation, a bug closed by the epic link, a won't-do sub-task, a duplicate with a target, a duplicate whose target is
 * not in the input, and an issue type and link type without a mapping).
 */
class JiraImportTest {

    private static BeadsImport.Converted converted() throws IOException {
        try (InputStream in = JiraImportTest.class.getResourceAsStream("/jira/bundles-proj.jsonl")) {
            assertThat(in).isNotNull();
            String text = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            return JiraImport.convert(JiraImport.parse(text), JiraImport.Fields.DEFAULT);
        }
    }

    private static JsonNode find(BeadsImport.Converted converted, String type, String id) {
        return converted.lines().stream()
                .filter(l -> type.equals(l.get("type").asString())
                        && l.get("id").asString().equals(id))
                .findFirst()
                .orElseThrow();
    }

    private static boolean droppedContains(BeadsImport.Converted converted, String text) {
        return converted.dropped().toString().contains(text);
    }

    @Test
    void statusCategoryAndResolutionGiveStatusAndCloseReason() throws IOException {
        BeadsImport.Converted c = converted();

        assertThat(find(c, "task", "PROJ-1").get("status").asString()).isEqualTo("started");
        assertThat(find(c, "task", "PROJ-2").get("status").asString()).isEqualTo("unstarted");
        JsonNode done = find(c, "task", "PROJ-3");
        assertThat(done.get("status").asString()).isEqualTo("completed");
        assertThat(done.get("closeReason").asString()).isEqualTo("done");
        assertThat(done.get("outputSummary").asString()).isEqualTo("Closed in Jira as Done");
        assertThat(done.get("outputFiles").isEmpty()).isTrue();
        JsonNode wontDo = find(c, "task", "PROJ-4");
        assertThat(wontDo.get("status").asString()).isEqualTo("canceled");
        assertThat(wontDo.get("closeReason").asString()).isEqualTo("wontdo");
        assertThat(find(c, "task", "PROJ-6").has("closeReason")).isFalse();
    }

    @Test
    void duplicateWithTargetInInputKeepsDuplicateOf() throws IOException {
        JsonNode t = find(converted(), "task", "PROJ-5");

        assertThat(t.get("status").asString()).isEqualTo("completed");
        assertThat(t.get("closeReason").asString()).isEqualTo("duplicate");
        assertThat(t.get("duplicateOf").asString()).isEqualTo("PROJ-3");
    }

    @Test
    void duplicateWithoutTargetBecomesWontdoWithOriginReason() throws IOException {
        BeadsImport.Converted c = converted();
        JsonNode t = find(c, "task", "PROJ-7");

        assertThat(t.get("closeReason").asString()).isEqualTo("wontdo");
        assertThat(t.has("duplicateOf")).isFalse();
        assertThat(t.get("labels").get("origin-reason").asString()).isEqualTo("duplicate");
    }

    @Test
    void duplicateLinkOutsideInputOrOnUnresolvedIssueIsListed() throws IOException {
        BeadsImport.Converted c = converted();

        assertThat(find(c, "task", "PROJ-6").has("duplicateOf")).isFalse();
        assertThat(droppedContains(c, "PROJ-42")).isTrue();
    }

    @Test
    void kindAndPriorityFollowTheTables() throws IOException {
        BeadsImport.Converted c = converted();

        assertThat(find(c, "task", "PROJ-1").get("kind").asString()).isEqualTo("epic");
        assertThat(find(c, "task", "PROJ-1").get("priority").asInt()).isEqualTo(1);
        assertThat(find(c, "task", "PROJ-2").get("kind").asString()).isEqualTo("feature");
        assertThat(find(c, "task", "PROJ-2").get("priority").asInt()).isEqualTo(0);
        assertThat(find(c, "task", "PROJ-3").get("kind").asString()).isEqualTo("bug");
        assertThat(find(c, "task", "PROJ-4").get("kind").asString()).isEqualTo("task");
        assertThat(find(c, "task", "PROJ-4").get("priority").asInt()).isEqualTo(2);
        // An unknown priority ("Trivial") and an unmapped issue type ("Improvement") are absent or listed, not guessed.
        assertThat(find(c, "task", "PROJ-6").has("priority")).isFalse();
        assertThat(find(c, "task", "PROJ-6").get("kind").asString()).isEqualTo("task");
        assertThat(droppedContains(c, "improvement")).isTrue();
    }

    @Test
    void labelsComponentsVersionsSprintsAndAssigneeBecomeLabels() throws IOException {
        BeadsImport.Converted c = converted();
        JsonNode labels = find(c, "task", "PROJ-2").get("labels");

        assertThat(labels.get("backend").asString()).isEqualTo("true");
        assertThat(labels.get("size").asString()).isEqualTo("M");
        assertThat(labels.get("component-Backend-API").asString()).isEqualTo("true");
        assertThat(labels.get("fixVersion-1.0").asString()).isEqualTo("true");
        assertThat(labels.get("sprint-Sprint-4").asString()).isEqualTo("true");
        assertThat(labels.get("assignee").asString()).isEqualTo("Alice");
        assertThat(find(c, "task", "PROJ-1").get("labels").get("area").asString())
                .isEqualTo("docs");
        assertThat(find(c, "task", "PROJ-1").get("labels").get("release").asString())
                .isEqualTo("true");
    }

    @Test
    void reservedLabelKeyIsPrefixed() throws IOException {
        JsonNode labels = find(converted(), "task", "PROJ-5").get("labels");

        assertThat(labels.get("src-task").asString()).isEqualTo("true");
        assertThat(labels.has("task")).isFalse();
    }

    @Test
    void storyPointsBecomeSizeAndOriginalEstimateBecomesDuration() throws IOException {
        JsonNode story = find(converted(), "task", "PROJ-2");

        assertThat(story.get("size").asInt()).isEqualTo(5);
        assertThat(story.get("estimatedDuration").asString()).isEqualTo("PT1H30M");
    }

    @Test
    void parentComesFromParentFieldOrEpicLink() throws IOException {
        BeadsImport.Converted c = converted();

        assertThat(find(c, "task", "PROJ-2").get("parent").asString()).isEqualTo("PROJ-1");
        assertThat(find(c, "task", "PROJ-3").get("parent").asString()).isEqualTo("PROJ-1");
        assertThat(find(c, "task", "PROJ-4").get("parent").asString()).isEqualTo("PROJ-2");
        assertThat(find(c, "task", "PROJ-1").has("parent")).isFalse();
    }

    @Test
    void blocksAndRelatesBecomeReferencesAndUnmappedLinksAreListed() throws IOException {
        BeadsImport.Converted c = converted();
        JsonNode story = find(c, "task", "PROJ-2");

        assertThat(story.get("blockedBy").get(0).asString()).isEqualTo("PROJ-3");
        assertThat(story.get("relatedTo").get(0).asString()).isEqualTo("PROJ-4");
        assertThat(find(c, "task", "PROJ-1").has("blockedBy")).isFalse();
        assertThat(droppedContains(c, "Cloners")).isTrue();
        assertThat(droppedContains(c, "PROJ-99")).isTrue();
    }

    @Test
    void descriptionADFBecomesMarkdownAndStringIsKept() throws IOException {
        BeadsImport.Converted c = converted();

        assertThat(find(c, "task", "PROJ-2").get("spec").asString())
                .isEqualTo("## Goal\n\nExpose `search` over HTTP.\n\n- Paginated\n- Filtered");
        assertThat(find(c, "task", "PROJ-3").get("spec").asString()).isEqualTo("Plain text spec");
    }

    @Test
    void commentsKeepAuthorDateAndLinkedBody() throws IOException {
        JsonNode comment = find(converted(), "comment", "PROJ-2.comment-1");

        assertThat(comment.get("task").asString()).isEqualTo("PROJ-2");
        assertThat(comment.get("body").asString())
                .isEqualTo(
                        "*Originally by Bob, 2026-01-04T09:00:00.000+00:00*\n\nLooks good, see [the spec](https://example.org/spec)");
    }

    @Test
    void externalRefKeepsKeyUrlAndNormalisedDates() throws IOException {
        JsonNode ref = find(converted(), "task", "PROJ-2").get("externalRef");

        assertThat(ref.get("system").asString()).isEqualTo("jira");
        assertThat(ref.get("key").asString()).isEqualTo("PROJ-2");
        assertThat(ref.get("url").asString()).isEqualTo("https://example.atlassian.net/browse/PROJ-2");
        assertThat(ref.get("author").asString()).isEqualTo("Carol");
        assertThat(ref.get("createdAt").asString()).isEqualTo("2026-01-02T11:00:00.000+00:00");
    }

    @Test
    void adfKeepsSpacingCodeIndentationAndNestedLists() {
        String body = """
                {"type":"doc","content":[
                  {"type":"paragraph","content":[
                    {"type":"text","text":"a "},
                    {"type":"text","text":"bold ","marks":[{"type":"strong"}]},
                    {"type":"text","text":"word"}]},
                  {"type":"codeBlock","content":[{"type":"text","text":"if x:\\n    y()"}]},
                  {"type":"bulletList","content":[{"type":"listItem","content":[
                    {"type":"paragraph","content":[{"type":"text","text":"outer"}]},
                    {"type":"bulletList","content":[{"type":"listItem","content":[
                      {"type":"paragraph","content":[{"type":"text","text":"inner"}]}]}]}]}]}]}
                """;

        assertThat(JiraImport.toText(Json.mapper().readTree(body)))
                .isEqualTo("a **bold** word\n\n```\nif x:\n    y()\n```\n\n- outer\n\n  - inner");
    }

    @Test
    void dueDateBecomesLabel() {
        String bundle = "{\"issue\":{\"key\":\"PROJ-1\",\"fields\":{\"duedate\":\"2026-03-01\"}}}";

        BeadsImport.Converted c = JiraImport.convert(JiraImport.parse(bundle), JiraImport.Fields.DEFAULT);

        assertThat(find(c, "task", "PROJ-1").get("labels").get("due").asString())
                .isEqualTo("2026-03-01");
    }

    @Test
    void duplicateKeysAreRejected() {
        String bundle = "{\"issue\":{\"key\":\"PROJ-1\",\"fields\":{}}}";

        assertThatThrownBy(
                        () -> JiraImport.convert(JiraImport.parse(bundle + "\n" + bundle), JiraImport.Fields.DEFAULT))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("appears twice");
    }

    @Test
    void lineWithoutKeyIsRejected() {
        assertThatThrownBy(() -> JiraImport.parse("{\"issue\":{\"fields\":{}}}"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("line 1");
    }

    @Test
    void siteIsTakenFromSelfLink() {
        assertThat(JiraImport.siteOf("https://example.atlassian.net/rest/api/3/issue/10001"))
                .isEqualTo("https://example.atlassian.net");
        assertThat(JiraImport.siteOf("not a link")).isEmpty();
    }
}
