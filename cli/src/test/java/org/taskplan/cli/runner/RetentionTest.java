package org.taskplan.cli.runner;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class RetentionTest {

    private static final Instant NOW = Instant.parse("2026-12-24T10:00:00Z");

    @TempDir
    Path root;

    private final RunnerLog log = new RunnerLog(
            new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8), Clock.systemUTC());

    private Path file(String name, int ageDays) throws IOException {
        Path file = root.resolve(name);
        Files.createDirectories(file.getParent());
        Files.writeString(file, "x");
        Files.setLastModifiedTime(file, FileTime.from(NOW.minus(Duration.ofDays(ageDays))));
        return file;
    }

    @Test
    void onlyOldRunLogsAndKeptDiffsAreDeleted() throws Exception {
        Path oldLog = file("runs/a.log", 8);
        Path newLog = file("runs/b.log", 6);
        Path oldDiff = file("kept/slot-1-a.diff", 8);
        Path newDiff = file("kept/slot-1-b.diff", 6);
        Path other = file("logs/slot-1.log", 100);
        Path unknown = file("kept/note.txt", 100);

        Retention.prune(root, Duration.ofDays(7), NOW, log);

        assertThat(oldLog).doesNotExist();
        assertThat(oldDiff).doesNotExist();
        assertThat(newLog).exists();
        assertThat(newDiff).exists();
        assertThat(other).exists();
        assertThat(unknown).exists();
    }

    @Test
    void aRootWithoutRunsIsLeftAlone() {
        Retention.prune(root, Duration.ofDays(7), NOW, log);

        assertThat(root).isEmptyDirectory();
    }
}
