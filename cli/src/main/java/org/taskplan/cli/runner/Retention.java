package org.taskplan.cli.runner;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Duration;
import java.time.Instant;

/**
 * Deletes what a runner leaves under its root for later reading once it is older than the retention: the run logs
 * {@code runs/*.log} and the kept diffs {@code kept/*.diff}. The age of a file is the time since it was last written.
 */
final class Retention {

    private Retention() {}

    /** A file that cannot be deleted is logged and left for the next pass. */
    static void prune(Path root, Duration retention, Instant now, RunnerLog log) {
        prune(root.resolve("runs"), "*.log", retention, now, log);
        prune(root.resolve("kept"), "*.diff", retention, now, log);
    }

    private static void prune(Path dir, String glob, Duration retention, Instant now, RunnerLog log) {
        int deleted = 0;
        try (DirectoryStream<Path> files = Files.newDirectoryStream(dir, glob)) {
            for (Path file : files) {
                try {
                    BasicFileAttributes attributes =
                            Files.readAttributes(file, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                    Duration age =
                            Duration.between(attributes.lastModifiedTime().toInstant(), now);
                    if (!attributes.isDirectory() && age.compareTo(retention) > 0 && Files.deleteIfExists(file)) {
                        deleted++;
                    }
                } catch (NoSuchFileException gone) {
                    // Stored or deleted meanwhile.
                } catch (IOException e) {
                    log.warn("retention.failed", "file", file.toString(), "message", e.toString());
                }
            }
        } catch (NoSuchFileException nothingYet) {
            return;
        } catch (IOException | UncheckedIOException e) {
            log.warn("retention.failed", "file", dir.toString(), "message", e.toString());
        }
        if (deleted > 0) {
            log.info("retention.deleted", "directory", dir.toString(), "files", deleted);
        }
    }
}
