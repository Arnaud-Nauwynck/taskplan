package org.taskplan.cli.cmd;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Stream;

/**
 * Copies a file backend's data directory for a backup (PRD-technical.md, Backup and restore). The copy is taken while the
 * server runs: the caller first forces a snapshot and passes its revision, and the copy starts with that snapshot file, then
 * copies everything else (log segments, audit files, the API key pepper, then the artifact blobs). Files that disappear during the copy (log segments
 * deleted by retention) are skipped: they are older than the snapshot, which covers them. A partly written last log line is
 * copied as is; restore truncates it, as after a crash. The {@code LOCK} file and unfinished {@code *.tmp} snapshots are not
 * copied.
 */
final class DataDirBackup {

    /** The lock file of a running server; never part of a backup. */
    static final String LOCK_FILE = "LOCK";

    private DataDirBackup() {}

    /**
     * Copies {@code dataDir} into {@code out}, which must be absent or an empty directory.
     *
     * @param revision the revision returned by the snapshot taken just before the copy
     * @return the number of files copied
     * @throws IOException when the data directory is missing, the target is not empty, or a copy fails
     */
    static int copy(Path dataDir, Path out, long revision) throws IOException {
        if (!Files.isDirectory(dataDir)) {
            throw new IOException("data directory not found: " + dataDir);
        }
        if (Files.exists(out) && (!Files.isDirectory(out) || hasEntries(out))) {
            throw new IOException("backup target must be a new or empty directory: " + out);
        }
        Files.createDirectories(out);
        int copied = 0;
        // the snapshot first: log segments copied afterwards then start no later than the one it covers
        Path snapshot = dataDir.resolve(String.format("snapshot-%012d.json", revision));
        if (Files.isRegularFile(snapshot)) {
            copyFile(snapshot, out.resolve(snapshot.getFileName()));
            copied++;
        }
        // artifact blobs last: a blob is written before the log record naming it, so none of the copied log misses its
        // blob
        Path blobs = dataDir.resolve("artifacts");
        List<Path> files = regularFiles(dataDir).stream()
                .sorted(Comparator.comparing((Path file) -> file.startsWith(blobs)))
                .toList();
        for (Path file : files) {
            Path relative = dataDir.relativize(file);
            if (file.equals(snapshot)
                    || relative.toString().equals(LOCK_FILE)
                    || relative.toString().endsWith(".tmp")) {
                continue;
            }
            try {
                copyFile(file, out.resolve(relative));
                copied++;
            } catch (NoSuchFileException e) {
                // deleted by log retention while copying: older than the snapshot, so not needed
            }
        }
        return copied;
    }

    private static void copyFile(Path source, Path target) throws IOException {
        Files.createDirectories(target.getParent());
        Files.copy(source, target, StandardCopyOption.REPLACE_EXISTING);
    }

    private static List<Path> regularFiles(Path dir) throws IOException {
        try (Stream<Path> paths = Files.walk(dir)) {
            return paths.filter(Files::isRegularFile).sorted().toList();
        }
    }

    private static boolean hasEntries(Path dir) throws IOException {
        try (Stream<Path> entries = Files.list(dir)) {
            return entries.findAny().isPresent();
        }
    }
}
