package org.taskplan.cli.vcs;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** {@link GitFiles} against real temporary git repositories: modified, added, untracked and committed-on-branch files. */
class GitFilesTest {

    @TempDir
    Path repo;

    private void git(String... args) throws IOException {
        List<String> command = new java.util.ArrayList<>(
                List.of("git", "-c", "user.name=t", "-c", "user.email=t@example.com", "-c", "commit.gpgsign=false"));
        command.addAll(List.of(args));
        Process process = new ProcessBuilder(command)
                .directory(repo.toFile())
                .redirectErrorStream(true)
                .start();
        process.getInputStream().readAllBytes();
        try {
            assertThat(process.waitFor()).as("git %s", String.join(" ", args)).isZero();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException(e);
        }
    }

    private void write(String name, String content) throws IOException {
        Path file = repo.resolve(name);
        Files.createDirectories(file.getParent());
        Files.writeString(file, content, StandardCharsets.UTF_8);
    }

    @Test
    void modifiedAddedAndUntrackedFilesWithExplicitBase() throws IOException {
        git("init", "-q");
        write("a.txt", "one");
        write("b.txt", "two");
        git("add", "-A");
        git("commit", "-q", "-m", "init");

        write("a.txt", "changed");
        write("sub/c.txt", "new and staged");
        git("add", "sub/c.txt");
        write("sub/untracked.txt", "untracked");
        write("ignored.log", "ignored");
        write(".gitignore", "*.log\n");

        List<String> files = GitFiles.changedFiles(repo, "HEAD");

        assertThat(files).containsExactly(".gitignore", "a.txt", "sub/c.txt", "sub/untracked.txt");
    }

    @Test
    void defaultBaseIsTheMergeBaseWithTheDefaultBranch() throws IOException {
        git("init", "-q");
        git("symbolic-ref", "HEAD", "refs/heads/main");
        write("a.txt", "one");
        git("add", "-A");
        git("commit", "-q", "-m", "init");
        git("checkout", "-q", "-b", "feature");
        write("a.txt", "two");
        git("commit", "-q", "-am", "work on feature");
        write("untracked.txt", "x");

        List<String> files = GitFiles.changedFiles(repo, null);

        assertThat(files).containsExactly("a.txt", "untracked.txt");
    }

    @Test
    void unknownBaseFailsWithAHint() throws IOException {
        git("init", "-q");
        write("a.txt", "one");
        git("add", "-A");
        git("commit", "-q", "-m", "init");
        git("symbolic-ref", "HEAD", "refs/heads/trunk");

        assertThatThrownBy(() -> GitFiles.changedFiles(repo, null))
                .isInstanceOf(IOException.class)
                .hasMessageContaining("TASKPLAN_BASE_REF");
    }

    @Test
    void nulSeparatedSplitsAndDropsEmptyParts() {
        assertThat(GitFiles.nulSeparated("a b\0c\0\0")).containsExactly("a b", "c");
        assertThat(GitFiles.nulSeparated("")).isEmpty();
    }
}
