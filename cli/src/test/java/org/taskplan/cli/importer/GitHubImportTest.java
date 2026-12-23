package org.taskplan.cli.importer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/**
 * The GitHub mapping against a recorded set of bundles ({@code test/resources/github/bundles-octo-hello.jsonl}, one
 * repository, with a pull request, a dangling blocker, every state reason and a parent link).
 */
class GitHubImportTest {

    private static final String REPO = "octo/hello";

    private static BeadsImport.Converted converted() throws IOException {
        try (InputStream in = GitHubImportTest.class.getResourceAsStream("/github/bundles-octo-hello.jsonl")) {
            assertThat(in).isNotNull();
            String text = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            return GitHubImport.convert(REPO, GitHubImport.parse(text));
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
    void pullRequestsAreSkippedAndListed() throws IOException {
        BeadsImport.Converted converted = converted();

        assertThat(converted.lines().stream().map(l -> l.get("id").asString())).doesNotContain("octo.hello.4");
        assertThat(droppedContains(converted, "pull requests are not imported")).isTrue();
    }

    @Test
    void issueFieldsMapStatusKindPriorityLabelsAndSize() throws IOException {
        JsonNode t = find(converted(), "task", "octo.hello.1");

        assertThat(t.get("title").asString()).isEqualTo("Plan the release");
        assertThat(t.get("spec").asString()).isEqualTo("Ship it.");
        assertThat(t.get("status").asString()).isEqualTo("unstarted");
        assertThat(t.get("kind").asString()).isEqualTo("bug");
        assertThat(t.get("priority").asInt()).isEqualTo(1);
        assertThat(t.get("size").asString()).isEqualTo("M");
        assertThat(t.get("labels").get("bug").asString()).isEqualTo("true");
        assertThat(t.get("labels").get("P1").asString()).isEqualTo("true");
        assertThat(t.get("labels").get("area").asString()).isEqualTo("docs");
        assertThat(t.get("labels").get("milestone").asString()).isEqualTo("v1.0");
        assertThat(t.get("labels").get("assignee").asString()).isEqualTo("alice");
        assertThat(t.get("labels").has("size")).isFalse();
    }

    @Test
    void externalRefKeepsTheGitHubKeyAndTheOriginIsSplitAcrossLabels() throws IOException {
        JsonNode t = find(converted(), "task", "octo.hello.1");

        assertThat(t.get("externalRef").get("system").asString()).isEqualTo("github");
        assertThat(t.get("externalRef").get("key").asString()).isEqualTo("octo/hello#1");
        assertThat(t.get("externalRef").get("author").asString()).isEqualTo("carol");
        assertThat(t.get("externalRef").get("url").asString()).isEqualTo("https://github.com/octo/hello/issues/1");
        // the source id is the origin-id label, which the import adds from the line id
        assertThat(t.get("id").asString()).isEqualTo("octo.hello.1");
    }

    @Test
    void secondAssigneeBecomesANoteAndCommentsKeepTheirAuthor() throws IOException {
        BeadsImport.Converted converted = converted();

        JsonNode note = find(converted, "comment", "octo.hello.1.assignees");
        assertThat(note.get("task").asString()).isEqualTo("octo.hello.1");
        assertThat(note.get("body").asString()).contains("Also assigned to: bob");

        JsonNode comment = find(converted, "comment", "octo.hello.1.comment-1");
        assertThat(comment.get("task").asString()).isEqualTo("octo.hello.1");
        assertThat(comment.get("body").asString()).startsWith("*Originally by dave, 2026-01-04T09:00:00Z*");
        assertThat(comment.get("body").asString()).endsWith("Looks good");
    }

    @Test
    void completedIssueIsDoneWithParentAndNoBlockers() throws IOException {
        JsonNode t = find(converted(), "task", "octo.hello.2");

        assertThat(t.get("status").asString()).isEqualTo("completed");
        assertThat(t.get("closeReason").asString()).isEqualTo("done");
        assertThat(t.get("outputSummary").asString()).isEqualTo("Closed on GitHub as completed");
        assertThat(t.get("outputFiles").isEmpty()).isTrue();
        assertThat(t.get("parent").asString()).isEqualTo("octo.hello.1");
        assertThat(t.get("kind").asString()).isEqualTo("task");
        assertThat(t.has("blockedBy")).isFalse();
    }

    @Test
    void blockerIsAReferenceOnlyWhenItIsInTheInput() throws IOException {
        BeadsImport.Converted converted = converted();

        assertThat(find(converted, "task", "octo.hello.1")
                        .get("blockedBy")
                        .get(0)
                        .asString())
                .isEqualTo("octo.hello.2");
        assertThat(find(converted, "task", "octo.hello.3").has("blockedBy")).isFalse();
        assertThat(droppedContains(converted, "target not in the input")).isTrue();
    }

    @Test
    void notPlannedIsWontdoAndDuplicateIsWontdoWithAReason() throws IOException {
        BeadsImport.Converted converted = converted();

        JsonNode notPlanned = find(converted, "task", "octo.hello.3");
        assertThat(notPlanned.get("closeReason").asString()).isEqualTo("wontdo");
        assertThat(notPlanned.get("labels").get("enhancement").asString()).isEqualTo("true");

        JsonNode duplicate = find(converted, "task", "octo.hello.5");
        assertThat(duplicate.get("closeReason").asString()).isEqualTo("wontdo");
        assertThat(duplicate.get("labels").get("origin-reason").asString()).isEqualTo("duplicate");
        assertThat(duplicate.get("labels").get("good-first-issue").asString()).isEqualTo("true");
        assertThat(duplicate.get("kind").asString()).isEqualTo("feature");
        assertThat(duplicate.get("parent").asString()).isEqualTo("octo.hello.1");
    }

    @Test
    void unmappedIssueTypeIsDroppedAndTheKindFallsBackToALabel() throws IOException {
        BeadsImport.Converted converted = converted();

        JsonNode t = find(converted, "task", "octo.hello.6");
        assertThat(t.get("kind").asString()).isEqualTo("feature");
        assertThat(t.get("status").asString()).isEqualTo("unstarted");
        assertThat(droppedContains(converted, "issue type has no kind mapping")).isTrue();
    }

    @Test
    void sourceIdsAreLabelValuesAndTheRepoMustBeOwnerSlashRepo() {
        assertThat(GitHubImport.sourceId("octo/hello", 12)).isEqualTo("octo.hello.12");
        assertThat(GitHubImport.lastNumber("https://api.github.com/repos/octo/hello/issues/42"))
                .isEqualTo(42);
        assertThat(GitHubImport.lastNumber("https://api.github.com/repos/octo/hello/issues/x"))
                .isEqualTo(-1);
        assertThatThrownBy(() -> GitHubImport.convert("octo", List.of()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("owner/repo");
    }

    @Test
    void aLineThatIsNotABundleIsRejectedWithItsNumber() {
        assertThatThrownBy(() -> GitHubImport.parse("{\"issue\":{\"title\":\"no number\"}}"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("line 1");
    }
}
