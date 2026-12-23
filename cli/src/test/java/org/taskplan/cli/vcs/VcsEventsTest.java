package org.taskplan.cli.vcs;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.InputStream;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.taskplan.client.Json;
import tools.jackson.databind.JsonNode;

/** The VCS linkage mapping: trailers in commit messages and PR bodies, and the updates recorded webhook payloads ask for. */
class VcsEventsTest {

    private static JsonNode recorded(String name) throws IOException {
        try (InputStream in = VcsEventsTest.class.getResourceAsStream("/github/webhook/" + name)) {
            return Json.mapper().readTree(in.readAllBytes());
        }
    }

    @Test
    void trailersAreReadPerKeyCaseInsensitivelyAndDeduplicated() {
        String text = "Subject\n\nTaskplan: 2026-12-19:1\ntaskplan: 2026-12-19:1\nCloses: 2026-12-19:2\nnot a trailer";

        assertThat(VcsTrailers.values(text, "Taskplan")).containsExactly("2026-12-19:1");
        assertThat(VcsTrailers.values(text, "closes")).containsExactly("2026-12-19:2");
        assertThat(VcsTrailers.values(null, "Closes")).isEmpty();
    }

    @Test
    void withTrailerAppendsAfterTheSubjectInANewParagraph() {
        assertThat(VcsTrailers.withTrailer("Add x\n", "Taskplan", "2026-12-19:1"))
                .isEqualTo("Add x\n\nTaskplan: 2026-12-19:1\n");
    }

    @Test
    void withTrailerJoinsAnExistingTrailerBlockAndIsIdempotent() {
        String once = VcsTrailers.withTrailer("Add x\n\nSigned-off-by: A <a@x>", "Taskplan", "2026-12-19:1");

        assertThat(once).isEqualTo("Add x\n\nSigned-off-by: A <a@x>\nTaskplan: 2026-12-19:1\n");
        assertThat(VcsTrailers.withTrailer(once, "Taskplan", "2026-12-19:1")).isEqualTo(once);
    }

    @Test
    void withTrailerOnEmptyMessageWritesOnlyTheTrailer() {
        assertThat(VcsTrailers.withTrailer("", "Taskplan", "2026-12-19:1")).isEqualTo("Taskplan: 2026-12-19:1\n");
    }

    @Test
    void mergedPullRequestClosesItsClosesTasksAndCommentsOnItsTaskplanTasks() throws IOException {
        List<VcsEvents.Op> ops = VcsEvents.plan(
                VcsEvents.PULL_REQUEST,
                recorded("pull_request_closed_merged.json"),
                List.of("server/Hello.java", "README.md"));

        assertThat(ops).hasSize(2);
        VcsEvents.Comment comment = (VcsEvents.Comment) ops.get(0);
        assertThat(comment.taskId()).isEqualTo("2026-12-19:123");
        assertThat(comment.body())
                .contains("https://github.com/octo/hello/pull/42")
                .contains("Add greeting endpoint");

        VcsEvents.Close close = (VcsEvents.Close) ops.get(1);
        assertThat(close.taskId()).isEqualTo("2026-12-19:124");
        assertThat(close.summary()).startsWith("Add greeting endpoint\n\nAdds GET /hello.");
        assertThat(close.files()).containsExactly("server/Hello.java", "README.md");
        assertThat(close.prUrl()).isEqualTo("https://github.com/octo/hello/pull/42");
    }

    @Test
    void pullRequestClosedWithoutMergeYieldsNothing() throws IOException {
        JsonNode payload = recorded("pull_request_closed_merged.json");
        ((tools.jackson.databind.node.ObjectNode) payload.path("pull_request")).put("merged", false);

        assertThat(VcsEvents.plan(VcsEvents.PULL_REQUEST, payload, List.of())).isEmpty();
    }

    @Test
    void pushCommentsOnTheTasksOfItsCommitsAndNeverCloses() throws IOException {
        List<VcsEvents.Op> ops = VcsEvents.plan(VcsEvents.PUSH, recorded("push_with_trailers.json"), List.of());

        assertThat(ops).hasSize(1);
        VcsEvents.Comment comment = (VcsEvents.Comment) ops.get(0);
        assertThat(comment.taskId()).isEqualTo("2026-12-19:123");
        assertThat(comment.body())
                .contains("https://github.com/octo/hello/commit/2222222222222222222222222222222222222222")
                .contains("2222222")
                .contains("feature/hello")
                .contains("Add hello route");
    }

    @Test
    void unknownEventsYieldNothing() throws IOException {
        assertThat(VcsEvents.plan("issues", recorded("push_with_trailers.json"), List.of()))
                .isEmpty();
    }
}
