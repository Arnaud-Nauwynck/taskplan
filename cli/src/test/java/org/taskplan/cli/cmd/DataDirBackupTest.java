package org.taskplan.cli.cmd;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class DataDirBackupTest {

    @TempDir
    Path root;

    @Test
    void copiesSnapshotSegmentsAndSecurityFilesButNotLockOrTempFiles() throws IOException {
        Path data = Files.createDirectories(root.resolve("data"));
        write(data.resolve("snapshot-000000000005.json"), "{snap}");
        write(data.resolve("snapshot-000000000009.json.tmp"), "partial");
        write(data.resolve("log-000001.jsonl"), "line\n");
        write(data.resolve("LOCK"), "");
        write(data.resolve("security/api-key-pepper"), "pepper");
        Path out = root.resolve("backup");

        int copied = DataDirBackup.copy(data, out, 5);

        assertThat(copied).isEqualTo(3);
        assertThat(files(out))
                .containsExactly("log-000001.jsonl", "security/api-key-pepper", "snapshot-000000000005.json");
        assertThat(Files.readString(out.resolve("snapshot-000000000005.json"))).isEqualTo("{snap}");
    }

    @Test
    void refusesANonEmptyTarget() throws IOException {
        Path data = Files.createDirectories(root.resolve("data"));
        Path out = Files.createDirectories(root.resolve("backup"));
        write(out.resolve("keep.txt"), "mine");

        assertThatThrownBy(() -> DataDirBackup.copy(data, out, 0))
                .isInstanceOf(IOException.class)
                .hasMessageContaining("must be a new or empty directory");
        assertThat(Files.readString(out.resolve("keep.txt"))).isEqualTo("mine");
    }

    @Test
    void refusesAMissingDataDirectory() {
        assertThatThrownBy(() -> DataDirBackup.copy(root.resolve("absent"), root.resolve("backup"), 0))
                .isInstanceOf(IOException.class)
                .hasMessageContaining("data directory not found");
    }

    private static void write(Path file, String content) throws IOException {
        Files.createDirectories(file.getParent());
        Files.writeString(file, content);
    }

    private static List<String> files(Path dir) throws IOException {
        try (Stream<Path> paths = Files.walk(dir)) {
            return paths.filter(Files::isRegularFile)
                    .map(p -> dir.relativize(p).toString().replace('\\', '/'))
                    .sorted()
                    .toList();
        }
    }
}
