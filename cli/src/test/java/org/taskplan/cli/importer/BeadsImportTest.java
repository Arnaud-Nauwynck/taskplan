package org.taskplan.cli.importer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/** The Beads mapping rules that do not need a server: labels, status, close reasons, references and ids. */
class BeadsImportTest {

    private static BeadsImport.Converted convert(String... issues) {
        return BeadsImport.convert(BeadsImport.parse(String.join("\n", issues)));
    }

    private static JsonNode task(BeadsImport.Converted converted, String id) {
        return converted.lines().stream()
                .filter(l -> "task".equals(l.get("type").asString())
                        && l.get("id").asString().equals(id))
                .findFirst()
                .orElseThrow();
    }

    @Test
    void labelsBecomeKeyValuePairsAndSizeMovesToTheBody() {
        JsonNode t = task(
                convert(
                        "{\"id\":\"b-1\",\"title\":\"t\",\"status\":\"open\",\"labels\":[\"area:mig\",\"urgent\",\"size=M\",\"Owner Name\"]}"),
                "b-1");

        assertThat(t.get("labels").get("area").asString()).isEqualTo("mig");
        assertThat(t.get("labels").get("urgent").asString()).isEqualTo("true");
        assertThat(t.get("labels").has("size")).isFalse();
        assertThat(t.get("size").asString()).isEqualTo("M");
        assertThat(t.get("labels").get("Owner-Name").asString()).isEqualTo("true");
    }

    @Test
    void reservedLabelKeysArePrefixedAndOrphanLabelsDropped() {
        BeadsImport.Converted converted =
                convert("{\"id\":\"b-1\",\"title\":\"t\",\"status\":\"open\",\"labels\":[\"workspace=x\",\"!!=y\"]}");

        JsonNode t = task(converted, "b-1");
        assertThat(t.get("labels").get("src-workspace").asString()).isEqualTo("x");
        assertThat(t.get("labels").has("workspace")).isFalse();
        assertThat(converted.dropped().toString()).contains("label has no usable key");
    }

    @Test
    void statusMapsAndUnmappedStatusIsKeptAsLabel() {
        BeadsImport.Converted converted = convert(
                "{\"id\":\"b-1\",\"title\":\"a\",\"status\":\"blocked\"}",
                "{\"id\":\"b-2\",\"title\":\"b\",\"status\":\"in_progress\"}",
                "{\"id\":\"b-3\",\"title\":\"c\",\"status\":\"closed\",\"close_reason\":\"done\"}");

        assertThat(task(converted, "b-1").get("status").asString()).isEqualTo("unstarted");
        assertThat(task(converted, "b-1").get("labels").get("origin-status").asString())
                .isEqualTo("blocked");
        assertThat(task(converted, "b-2").get("status").asString()).isEqualTo("started");
        assertThat(task(converted, "b-2").get("labels").has("origin-status")).isFalse();
        assertThat(task(converted, "b-3").get("status").asString()).isEqualTo("completed");
    }

    @Test
    void closeReasonTextSelectsDoneWontdoOrDuplicate() {
        BeadsImport.Converted converted = convert(
                "{\"id\":\"b-1\",\"title\":\"a\",\"status\":\"closed\",\"close_reason\":\"Shipped\"}",
                "{\"id\":\"b-2\",\"title\":\"b\",\"status\":\"closed\",\"close_reason\":\"Won't do, out of scope\"}",
                "{\"id\":\"b-3\",\"title\":\"c\",\"status\":\"closed\",\"close_reason\":\"Duplicate of b-1\"}",
                "{\"id\":\"b-4\",\"title\":\"d\",\"status\":\"closed\"}");

        assertThat(task(converted, "b-1").get("closeReason").asString()).isEqualTo("done");
        assertThat(task(converted, "b-1").get("outputSummary").asString()).isEqualTo("Shipped");
        assertThat(task(converted, "b-2").get("closeReason").asString()).isEqualTo("wontdo");
        // Without an imported duplicates target, a duplicate cannot be closed as duplicate (admission needs
        // duplicateOf).
        assertThat(task(converted, "b-3").get("closeReason").asString()).isEqualTo("wontdo");
        assertThat(task(converted, "b-3").get("labels").get("origin-reason").asString())
                .isEqualTo("duplicate");
        assertThat(task(converted, "b-4").get("closeReason").asString()).isEqualTo("done");
        assertThat(task(converted, "b-4").get("outputSummary").asString()).isEqualTo("Imported from Beads");
    }

    @Test
    void duplicatesDependencyWithImportedTargetKeepsDuplicateClose() {
        BeadsImport.Converted converted = convert(
                "{\"id\":\"b-1\",\"title\":\"a\",\"status\":\"open\"}",
                "{\"id\":\"b-2\",\"title\":\"b\",\"status\":\"closed\",\"close_reason\":\"duplicate\","
                        + "\"dependencies\":[{\"issue_id\":\"b-2\",\"depends_on_id\":\"b-1\",\"type\":\"duplicates\"}]}");

        JsonNode t = task(converted, "b-2");
        assertThat(t.get("closeReason").asString()).isEqualTo("duplicate");
        assertThat(t.get("duplicateOf").asString()).isEqualTo("b-1");
    }

    @Test
    void referencesToUnknownTargetsAndSecondParentsAreDropped() {
        BeadsImport.Converted converted = convert(
                "{\"id\":\"b-1\",\"title\":\"a\",\"status\":\"open\"}",
                "{\"id\":\"b-3\",\"title\":\"c\",\"status\":\"open\"}",
                "{\"id\":\"b-2\",\"title\":\"b\",\"status\":\"open\",\"dependencies\":["
                        + "{\"issue_id\":\"b-2\",\"depends_on_id\":\"b-1\",\"type\":\"parent-child\"},"
                        + "{\"issue_id\":\"b-2\",\"depends_on_id\":\"b-9\",\"type\":\"blocks\"},"
                        + "{\"issue_id\":\"b-2\",\"depends_on_id\":\"b-1\",\"type\":\"related\"},"
                        + "{\"issue_id\":\"b-2\",\"depends_on_id\":\"b-2\",\"type\":\"blocks\"},"
                        + "{\"issue_id\":\"b-2\",\"depends_on_id\":\"b-3\",\"type\":\"parent-child\"},"
                        + "{\"issue_id\":\"b-2\",\"depends_on_id\":\"b-1\",\"type\":\"waits-for\"}]}");

        JsonNode t = task(converted, "b-2");
        assertThat(t.get("parent").asString()).isEqualTo("b-1");
        assertThat(t.get("relatedTo").get(0).asString()).isEqualTo("b-1");
        assertThat(t.has("blockedBy")).isFalse();
        assertThat(converted.dropped()).hasSize(4);
        assertThat(converted.dropped().toString())
                .contains("target not in the file")
                .contains("self reference")
                .contains("a second parent is not kept")
                .contains("dependency type has no taskplan field");
    }

    @Test
    void commentsFollowTasksWithOriginalAuthorInBody() {
        BeadsImport.Converted converted = convert(
                "{\"id\":\"b-1\",\"title\":\"a\",\"status\":\"open\",\"comments\":["
                        + "{\"author\":\"bob\",\"text\":\"first\",\"created_at\":\"2026-12-21T10:00:00Z\"},"
                        + "{\"text\":\"second\"}]}",
                "{\"id\":\"b-2\",\"title\":\"b\",\"status\":\"open\"}");

        List<JsonNode> lines = converted.lines();
        assertThat(lines.stream().map(l -> l.get("type").asString()).toList())
                .containsExactly("task", "task", "comment", "comment");
        JsonNode first = lines.get(2);
        assertThat(first.get("task").asString()).isEqualTo("b-1");
        assertThat(first.get("id").asString()).isEqualTo("b-1.comment-1");
        assertThat(first.get("body").asString()).isEqualTo("*Originally by bob, 2026-12-21T10:00:00Z*\n\nfirst");
        assertThat(lines.get(3).get("body").asString()).startsWith("*Originally by unknown*");
    }

    @Test
    void specKeepsDescriptionAndAppendsSections() {
        JsonNode t = task(
                convert("{\"id\":\"b-1\",\"title\":\"a\\nb\",\"description\":\"text\",\"design\":\"D\","
                        + "\"acceptance_criteria\":\"A\",\"notes\":\"N\",\"status\":\"open\"}"),
                "b-1");

        assertThat(t.get("title").asString()).isEqualTo("a b");
        assertThat(t.get("spec").asString())
                .isEqualTo("text\n\n## Design\n\nD\n\n## Acceptance criteria\n\nA\n\n## Notes\n\nN");
    }

    @Test
    void idsThatCannotBeLabelValuesAreRefused() {
        assertThatThrownBy(() -> convert("{\"id\":\"has space\",\"title\":\"a\",\"status\":\"open\"}"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("origin-id");
    }

    @Test
    void duplicateIdsAreRefused() {
        assertThatThrownBy(() -> convert(
                        "{\"id\":\"b-1\",\"title\":\"a\",\"status\":\"open\"}",
                        "{\"id\":\"b-1\",\"title\":\"b\",\"status\":\"open\"}"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("appears twice");
    }

    @Test
    void lineThatIsNotAnIssueIsRefusedByParse() {
        assertThatThrownBy(() -> BeadsImport.parse("{\"title\":\"no id\"}"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("line 1");
    }
}
