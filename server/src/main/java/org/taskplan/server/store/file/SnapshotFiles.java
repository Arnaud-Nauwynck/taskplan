package org.taskplan.server.store.file;

import static java.nio.file.StandardOpenOption.CREATE;
import static java.nio.file.StandardOpenOption.READ;
import static java.nio.file.StandardOpenOption.TRUNCATE_EXISTING;
import static java.nio.file.StandardOpenOption.WRITE;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.taskplan.server.core.Resource;
import org.taskplan.server.core.ResourceCodec;
import org.taskplan.server.core.ResourceKey;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * The {@code snapshot-<revision>.json} files of a data directory. Stateless: it works on what the store captured under
 * its lock, so no lock is held while a file is written.
 */
final class SnapshotFiles {

    private static final Logger LOG = LoggerFactory.getLogger(SnapshotFiles.class);
    private static final int FORMAT = 1;
    private static final Pattern NAME = Pattern.compile("snapshot-(\\d{12})\\.json");
    private static final Pattern TEMP_NAME = Pattern.compile("snapshot-\\d{12}\\.json\\.tmp");
    private static final JsonMapper JSON = JsonMapper.builder().build();

    /** A snapshot file found on disk, by the revision in its name. */
    record SnapshotFile(long revision, Path path) {}

    /** A loaded, validated snapshot. */
    record Snapshot(
            long revision,
            int segment,
            long compactedRevision,
            Map<String, Long> dayCounters,
            Map<ResourceKey, Resource> objects) {}

    /** The state copied under the store lock for one snapshot. */
    record Capture(
            long revision,
            int segment,
            long compactedRevision,
            long appends,
            List<Resource> objects,
            Map<String, Long> dayCounters) {}

    private final Path dataDir;

    SnapshotFiles(Path dataDir) {
        this.dataDir = dataDir;
    }

    /** Snapshot files on disk, newest first. */
    List<SnapshotFile> list() {
        try (Stream<Path> files = Files.list(dataDir)) {
            return files.map(p -> {
                        var matcher = NAME.matcher(p.getFileName().toString());
                        return matcher.matches() ? new SnapshotFile(Long.parseLong(matcher.group(1)), p) : null;
                    })
                    .filter(f -> f != null)
                    .sorted(Comparator.comparingLong(SnapshotFile::revision).reversed())
                    .toList();
        } catch (IOException e) {
            throw new UncheckedIOException("cannot list snapshots in " + dataDir, e);
        }
    }

    /** Removes the temporary files of writes that a crash interrupted. */
    void deleteUnfinished() throws IOException {
        try (Stream<Path> files = Files.list(dataDir)) {
            for (Path p : files.filter(
                            p -> TEMP_NAME.matcher(p.getFileName().toString()).matches())
                    .toList()) {
                LOG.warn("removing unfinished snapshot {}", p);
                Files.deleteIfExists(p);
            }
        }
    }

    /** The newest snapshot that loads and validates, or null; corrupt ones are skipped with a warning. */
    Snapshot newestValid() {
        for (SnapshotFile file : list()) {
            try {
                return read(file);
            } catch (IOException | RuntimeException e) {
                LOG.warn("ignoring unreadable snapshot {}: {}", file.path(), e.getMessage());
            }
        }
        return null;
    }

    /** Writes the capture to a temporary file, fsyncs it and renames it into place. */
    void write(Capture capture) {
        Path path = dataDir.resolve(String.format("snapshot-%012d.json", capture.revision()));
        Path temp = path.resolveSibling(path.getFileName() + ".tmp");
        try {
            try (FileChannel channel = FileChannel.open(temp, CREATE, TRUNCATE_EXISTING, WRITE)) {
                ByteBuffer buffer = ByteBuffer.wrap(encode(capture));
                while (buffer.hasRemaining()) {
                    channel.write(buffer);
                }
                channel.force(true);
            }
            Files.move(temp, path, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            try (FileChannel directory = FileChannel.open(dataDir, READ)) {
                directory.force(true);
            }
        } catch (IOException e) {
            try {
                Files.deleteIfExists(temp);
            } catch (IOException suppressed) {
                e.addSuppressed(suppressed);
            }
            throw new UncheckedIOException("cannot write snapshot " + path, e);
        }
    }

    /** Loads and validates a snapshot file; throws when it is incomplete or inconsistent with its name. */
    Snapshot read(SnapshotFile file) throws IOException {
        Path path = file.path();
        JsonNode root = JSON.readTree(Files.readAllBytes(path));
        if (root == null || !root.isObject()) {
            throw new IllegalStateException("snapshot " + path + " is not a JSON object");
        }
        if (root.get("format") == null || root.get("format").intValue() != FORMAT) {
            throw new IllegalStateException("snapshot " + path + " has an unsupported format");
        }
        long revision = root.get("revision").longValue();
        if (revision != file.revision()) {
            throw new IllegalStateException("snapshot " + path + " holds revision " + revision + ", not its name's");
        }
        Map<String, Long> counters = new HashMap<>();
        for (Map.Entry<String, JsonNode> entry : root.get("dayCounters").properties()) {
            counters.put(entry.getKey(), entry.getValue().longValue());
        }
        Map<ResourceKey, Resource> state = new HashMap<>();
        for (JsonNode item : root.get("objects")) {
            Resource resource = ResourceCodec.fromJson(JSON.writeValueAsBytes(item));
            if (state.put(ResourceKey.of(resource), resource) != null) {
                throw new IllegalStateException("snapshot " + path + " holds a resource twice: " + resource.id());
            }
        }
        return new Snapshot(
                revision,
                root.get("segment").intValue(),
                root.get("compactedRevision").longValue(),
                counters,
                state);
    }

    private static byte[] encode(Capture capture) {
        ObjectNode header = JSON.createObjectNode();
        header.put("format", FORMAT);
        header.put("revision", capture.revision());
        header.put("segment", capture.segment());
        header.put("compactedRevision", capture.compactedRevision());
        ObjectNode counters = header.putObject("dayCounters");
        capture.dayCounters().forEach((day, n) -> counters.put(day, n.longValue()));
        // the header is a complete object; reopen it to append the resources as one array
        String head = JSON.writeValueAsString(header);
        StringBuilder text = new StringBuilder(head.length() + capture.objects().size() * 128);
        text.append(head, 0, head.length() - 1).append(",\"objects\":[");
        boolean first = true;
        for (Resource resource : capture.objects()) {
            if (!first) {
                text.append(',');
            }
            first = false;
            text.append(ResourceCodec.toJson(resource));
        }
        text.append("]}\n");
        return text.toString().getBytes(StandardCharsets.UTF_8);
    }
}
