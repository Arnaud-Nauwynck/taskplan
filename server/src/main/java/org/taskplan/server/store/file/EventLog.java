package org.taskplan.server.store.file;

import static java.nio.file.StandardOpenOption.APPEND;
import static java.nio.file.StandardOpenOption.CREATE;
import static java.nio.file.StandardOpenOption.READ;
import static java.nio.file.StandardOpenOption.WRITE;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.TreeMap;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The segment files of the event log: append, rotation, replay and deletion. Not thread-safe: apart from {@link #path}
 * and {@link #fsyncDirectory}, every method is called during recovery or with the store lock held.
 */
final class EventLog {

    private static final Logger LOG = LoggerFactory.getLogger(EventLog.class);
    private static final Pattern SEGMENT_NAME = Pattern.compile("\\d{8}\\.jsonl");

    private final Path dir;
    private final long segmentBytes;
    /** Revision at the end of each closed segment (the current one once rotated): an upper bound of its events. */
    private final TreeMap<Integer, Long> stamps = new TreeMap<>();

    private FileChannel segment;
    private int number;
    private long size;

    EventLog(Path dir, long segmentBytes) {
        this.dir = dir;
        this.segmentBytes = segmentBytes;
    }

    /** The segment files, oldest first. */
    List<Path> segments() throws IOException {
        try (Stream<Path> files = Files.list(dir)) {
            return files.filter(p ->
                            SEGMENT_NAME.matcher(p.getFileName().toString()).matches())
                    .sorted(Comparator.comparing(p -> p.getFileName().toString()))
                    .toList();
        }
    }

    static int numberOf(Path segment) {
        return Integer.parseInt(segment.getFileName().toString().substring(0, 8));
    }

    Path path(int segmentNumber) {
        return dir.resolve(String.format("%08d.jsonl", segmentNumber));
    }

    /**
     * Replays every segment in order and opens the last one for appending, or a new segment {@code first} when there is
     * none. A torn or unparseable last line of the last segment is truncated; any other bad line fails.
     *
     * @param apply receives each record
     * @param revision the revision after the records applied so far, stamped on each segment
     */
    void recover(Consumer<LogRecord> apply, LongSupplier revision, int first) throws IOException {
        List<Path> found = segments();
        if (found.isEmpty()) {
            open(first);
            return;
        }
        for (Path path : found) {
            replay(path, path == found.getLast(), apply);
            stamps.put(numberOf(path), revision.getAsLong());
        }
        open(numberOf(found.getLast()));
    }

    /**
     * Writes one line to the current segment, rotating first when it is full.
     *
     * @param revision the revision before this line, stamped on the segment when it is rotated
     */
    void append(byte[] line, long revision) throws IOException {
        if (size >= segmentBytes) {
            segment.force(true);
            segment.close();
            stamps.put(number, revision);
            open(number + 1);
        }
        ByteBuffer buffer = ByteBuffer.wrap(line);
        while (buffer.hasRemaining()) {
            size += segment.write(buffer);
        }
    }

    /** The channel of the current segment. */
    FileChannel channel() {
        return segment;
    }

    int number() {
        return number;
    }

    /** A copy of the segment number to end revision map. */
    TreeMap<Integer, Long> stamps() {
        return new TreeMap<>(stamps);
    }

    /** Forgets a segment whose file was deleted. */
    void forget(int segmentNumber) {
        stamps.remove(segmentNumber);
    }

    /** Makes the creation or removal of segment files durable; a failure is only logged. */
    void fsyncDirectory() {
        try (FileChannel channel = FileChannel.open(dir, READ)) {
            channel.force(true);
        } catch (IOException e) {
            LOG.debug("cannot fsync log directory {}", dir, e);
        }
    }

    void close() throws IOException {
        if (segment != null && segment.isOpen()) {
            segment.force(true);
            segment.close();
        }
    }

    private void open(int segmentNumber) throws IOException {
        segment = FileChannel.open(path(segmentNumber), CREATE, WRITE, APPEND);
        number = segmentNumber;
        size = segment.size();
        fsyncDirectory();
    }

    private void replay(Path path, boolean last, Consumer<LogRecord> apply) throws IOException {
        byte[] bytes = Files.readAllBytes(path);
        int pos = 0;
        while (pos < bytes.length) {
            int nl = indexOfNewline(bytes, pos);
            if (nl < 0) {
                if (!last) {
                    throw corrupt(path, "unterminated line at byte " + pos, null);
                }
                truncateTail(path, pos, "unterminated last line");
                return;
            }
            LogRecord record;
            try {
                record = LogRecord.parse(Arrays.copyOfRange(bytes, pos, nl));
            } catch (RuntimeException e) {
                if (last && nl + 1 == bytes.length) {
                    truncateTail(path, pos, "unparseable last line");
                    return;
                }
                throw corrupt(path, "unparseable line at byte " + pos, e);
            }
            apply.accept(record);
            pos = nl + 1;
        }
    }

    private static int indexOfNewline(byte[] bytes, int from) {
        for (int i = from; i < bytes.length; i++) {
            if (bytes[i] == '\n') {
                return i;
            }
        }
        return -1;
    }

    private static void truncateTail(Path path, long size, String reason) throws IOException {
        LOG.warn("truncating {} at byte {}: {}", path, size, reason);
        try (FileChannel channel = FileChannel.open(path, WRITE)) {
            channel.truncate(size);
            channel.force(true);
        }
    }

    static IllegalStateException corrupt(Path path, String detail, Throwable cause) {
        return new IllegalStateException("corrupt event log " + path + ": " + detail, cause);
    }
}
