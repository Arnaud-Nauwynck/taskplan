package org.taskplan.cli.importer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/**
 * The Linear mapping against a recorded team ({@code test/resources/linear/bundles-team.jsonl}: a started issue with a type
 * label, a triage issue blocked by an issue and related to another, a completed sub-issue, a canceled duplicate with a target,
 * and a canceled issue with a duplicate target outside the input, an unmapped relation type and a parent outside the input).
 */
class LinearImportTest {

    private static BeadsImport.Converted converted() throws IOException {
        try (InputStream in = LinearImportTest.class.getResourceAsStream("/linear/bundles-team.jsonl")) {
            assertThat(in).isNotNull();
            String text = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            return LinearImport.convert(LinearImport.parse(text));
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
    void stateTypeGivesStatusAndCanceledOrCompletedGivesCloseReason() throws IOException {
        BeadsImport.Converted c = converted();

        assertThat(find(c, "task", "ENG-1").get("status").asString()).isEqualTo("started");
        assertThat(find(c, "task", "ENG-2").get("status").asString()).isEqualTo("backlog");
        JsonNode done = find(c, "task", "ENG-3");
        assertThat(done.get("status").asString()).isEqualTo("completed");
        assertThat(done.get("closeReason").asString()).isEqualTo("done");
        assertThat(done.get("outputSummary").asString()).isEqualTo("Closed in Linear as Done");
        assertThat(done.get("outputFiles").isEmpty()).isTrue();
        assertThat(find(c, "task", "ENG-1").has("closeReason")).isFalse();
    }

    @Test
    void duplicateWithTargetInInputKeepsDuplicateOf() throws IOException {
        JsonNode t = find(converted(), "task", "ENG-4");

        assertThat(t.get("status").asString()).isEqualTo("canceled");
        assertThat(t.get("closeReason").asString()).isEqualTo("duplicate");
        assertThat(t.get("duplicateOf").asString()).isEqualTo("ENG-1");
    }

    @Test
    void canceledWithoutInputTargetBecomesWontdoAndDuplicateIsListed() throws IOException {
        BeadsImport.Converted c = converted();
        JsonNode t = find(c, "task", "ENG-5");

        assertThat(t.get("closeReason").asString()).isEqualTo("wontdo");
        assertThat(t.has("duplicateOf")).isFalse();
        assertThat(droppedContains(c, "ENG-404")).isTrue();
    }

    @Test
    void priorityKindAndSizeFollowTheTables() throws IOException {
        BeadsImport.Converted c = converted();

        assertThat(find(c, "task", "ENG-1").get("priority").asInt()).isZero();
        assertThat(find(c, "task", "ENG-3").get("priority").asInt()).isEqualTo(3);
        assertThat(find(c, "task", "ENG-5").get("priority").asInt()).isEqualTo(1);
        assertThat(find(c, "task", "ENG-2").has("priority")).isFalse();
        assertThat(find(c, "task", "ENG-1").get("kind").asString()).isEqualTo("feature");
        assertThat(find(c, "task", "ENG-2").get("kind").asString()).isEqualTo("task");
        assertThat(find(c, "task", "ENG-1").get("size").asInt()).isEqualTo(3);
        assertThat(find(c, "task", "ENG-2").has("size")).isFalse();
    }

    @Test
    void typeLabelIsConsumedAndUnmappedTypeIsListed() throws IOException {
        BeadsImport.Converted c = converted();
        JsonNode spike = find(c, "task", "ENG-5");

        assertThat(spike.get("kind").asString()).isEqualTo("task");
        assertThat(spike.get("labels").has("type")).isFalse();
        assertThat(find(c, "task", "ENG-1").get("labels").has("type")).isFalse();
        assertThat(droppedContains(c, "type label has no kind mapping")).isTrue();
    }

    @Test
    void projectCycleAssigneeDueAndAreaLabelsBecomeLabels() throws IOException {
        JsonNode labels = find(converted(), "task", "ENG-1").get("labels");

        assertThat(labels.get("project").asString()).isEqualTo("Launch");
        assertThat(labels.get("cycle").asString()).isEqualTo("Cycle-4");
        assertThat(labels.get("assignee").asString()).isEqualTo("Bob");
        assertThat(labels.get("due").asString()).isEqualTo("2026-02-01");
        assertThat(labels.get("area").asString()).isEqualTo("docs");
    }

    @Test
    void reservedLabelKeyIsPrefixed() throws IOException {
        JsonNode labels = find(converted(), "task", "ENG-2").get("labels");

        assertThat(labels.get("src-task").asString()).isEqualTo("true");
        assertThat(labels.has("task")).isFalse();
    }

    @Test
    void blockersRelationsAndParentFollowTheTargetsInInput() throws IOException {
        BeadsImport.Converted c = converted();

        assertThat(find(c, "task", "ENG-2").get("blockedBy").get(0).asString()).isEqualTo("ENG-3");
        assertThat(find(c, "task", "ENG-2").get("blockedBy").size()).isEqualTo(1);
        assertThat(find(c, "task", "ENG-2").get("relatedTo").get(0).asString()).isEqualTo("ENG-1");
        assertThat(find(c, "task", "ENG-1").get("relatedTo").get(0).asString()).isEqualTo("ENG-2");
        assertThat(find(c, "task", "ENG-2").get("parent").asString()).isEqualTo("ENG-1");
        assertThat(find(c, "task", "ENG-3").get("parent").asString()).isEqualTo("ENG-1");
        assertThat(find(c, "task", "ENG-3").has("blockedBy")).isFalse();
        assertThat(droppedContains(c, "ENG-99")).isTrue();
        assertThat(droppedContains(c, "similar")).isTrue();
        assertThat(find(c, "task", "ENG-5").has("parent")).isFalse();
        assertThat(droppedContains(c, "ENG-404")).isTrue();
    }

    @Test
    void commentsKeepAuthorDateAndBody() throws IOException {
        JsonNode comment = find(converted(), "comment", "ENG-1.comment-1");

        assertThat(comment.get("task").asString()).isEqualTo("ENG-1");
        assertThat(comment.get("body").asString())
                .isEqualTo("*Originally by Dave, 2026-01-04T09:00:00.000Z*\n\nLooks good.");
    }

    @Test
    void descriptionStaysMarkdownAndExternalRefKeepsKeyUrlAndDates() throws IOException {
        JsonNode t = find(converted(), "task", "ENG-1");
        JsonNode ref = t.get("externalRef");

        assertThat(t.get("spec").asString()).isEqualTo("## Goal\nShip it.");
        assertThat(ref.get("system").asString()).isEqualTo("linear");
        assertThat(ref.get("key").asString()).isEqualTo("ENG-1");
        assertThat(ref.get("url").asString()).isEqualTo("https://linear.app/acme/issue/ENG-1");
        assertThat(ref.get("author").asString()).isEqualTo("Carol");
        assertThat(ref.get("createdAt").asString()).isEqualTo("2026-01-02T10:00:00.000Z");
    }

    @Test
    void duplicateIdentifiersAreRejected() {
        String line = "{\"issue\":{\"identifier\":\"ENG-1\"}}\n";

        assertThatThrownBy(() -> LinearImport.convert(LinearImport.parse(line + line)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("appears twice");
    }

    @Test
    void lineWithoutIdentifierIsRejected() {
        assertThatThrownBy(() -> LinearImport.parse("{\"issue\":{\"title\":\"x\"}}"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("line 1");
    }

    @Test
    void priorityTableMapsLinearValues() {
        assertThat(LinearImport.priority(0)).isNull();
        assertThat(LinearImport.priority(1)).isZero();
        assertThat(LinearImport.priority(2)).isEqualTo(1);
        assertThat(LinearImport.priority(3)).isEqualTo(2);
        assertThat(LinearImport.priority(4)).isEqualTo(3);
    }
}
