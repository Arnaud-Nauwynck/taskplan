package org.taskplan.server.store.file;

import static java.nio.file.StandardOpenOption.APPEND;
import static java.nio.file.StandardOpenOption.CREATE;
import static java.nio.file.StandardOpenOption.WRITE;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.taskplan.server.core.AuditRecord;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * The audit log of the file backend: one JSON Lines file per UTC month ({@code audit/2026-12.jsonl}), one record per line
 * (see {@link AuditRecord#toJsonLine()}). Audit files are never compacted or pruned with the event log.
 *
 * <p>A torn last line of the newest file (a crash in the middle of an append) is truncated with a warning; any other bad
 * line fails the load.
 */
final class AuditFiles {

    private static final Logger LOG = LoggerFactory.getLogger(AuditFiles.class);
    private static final Pattern MONTH_FILE = Pattern.compile("\\d{4}-\\d{2}\\.jsonl");
    private static final DateTimeFormatter MONTH =
            DateTimeFormatter.ofPattern("yyyy-MM").withZone(ZoneOffset.UTC);
    private static final JsonMapper JSON = JsonMapper.builder().build();

    static final String AUDIT_DIR = "audit";

    private AuditFiles() {}

    /** Every record in {@code dir}, in revision order. A missing directory holds no records. */
    static List<AuditRecord> readAll(Path dir) throws IOException {
        List<AuditRecord> records = new ArrayList<>();
        if (!Files.isDirectory(dir)) {
            return records;
        }
        List<Path> files;
        try (Stream<Path> listing = Files.list(dir)) {
            files = listing.filter(
                            p -> MONTH_FILE.matcher(p.getFileName().toString()).matches())
                    .sorted()
                    .toList();
        }
        for (int i = 0; i < files.size(); i++) {
            readFile(files.get(i), i == files.size() - 1, records);
        }
        return records;
    }

    private static void readFile(Path file, boolean newest, List<AuditRecord> into) throws IOException {
        byte[] bytes = Files.readAllBytes(file);
        int pos = 0;
        while (pos < bytes.length) {
            int nl = indexOfNewline(bytes, pos);
            boolean complete = nl >= 0;
            int end = complete ? nl : bytes.length;
            try {
                into.add(parse(bytes, pos, end));
            } catch (RuntimeException e) {
                if (newest && !complete) {
                    LOG.warn("truncating torn audit record at byte {} of {}", pos, file);
                    try (FileChannel channel = FileChannel.open(file, WRITE)) {
                        channel.truncate(pos);
                    }
                    return;
                }
                throw new IllegalStateException("corrupt audit file " + file + " at byte " + pos, e);
            }
            pos = complete ? nl + 1 : bytes.length;
        }
    }

    private static AuditRecord parse(byte[] bytes, int from, int to) {
        JsonNode node = JSON.readTree(Arrays.copyOfRange(bytes, from, to));
        return AuditRecord.fromJsonNode(node);
    }

    private static int indexOfNewline(byte[] bytes, int from) {
        for (int i = from; i < bytes.length; i++) {
            if (bytes[i] == '\n') {
                return i;
            }
        }
        return -1;
    }

    /**
     * Appends the records to the monthly files of {@code dir} and forces them to disk. Caller serialises writers.
     */
    static void append(Path dir, List<AuditRecord> records) throws IOException {
        if (records.isEmpty()) {
            return;
        }
        Files.createDirectories(dir);
        Map<String, StringBuilder> byMonth = new TreeMap<>();
        for (AuditRecord record : records) {
            byMonth.computeIfAbsent(MONTH.format(record.time()), m -> new StringBuilder())
                    .append(record.toJsonLine())
                    .append('\n');
        }
        for (Map.Entry<String, StringBuilder> month : byMonth.entrySet()) {
            Path file = dir.resolve(month.getKey() + ".jsonl");
            try (FileChannel channel = FileChannel.open(file, WRITE, APPEND, CREATE)) {
                ByteBuffer buffer = ByteBuffer.wrap(month.getValue().toString().getBytes(StandardCharsets.UTF_8));
                while (buffer.hasRemaining()) {
                    channel.write(buffer);
                }
                channel.force(false);
            }
        }
    }
}
