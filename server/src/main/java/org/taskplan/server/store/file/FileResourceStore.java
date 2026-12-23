package org.taskplan.server.store.file;

import static java.nio.file.StandardOpenOption.APPEND;
import static java.nio.file.StandardOpenOption.CREATE;
import static java.nio.file.StandardOpenOption.READ;
import static java.nio.file.StandardOpenOption.WRITE;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.ClosedChannelException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileStore;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.LocalDate;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.function.Consumer;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.taskplan.server.core.ApiExceptions.GoneException;
import org.taskplan.server.core.Event;
import org.taskplan.server.core.Event.EventType;
import org.taskplan.server.core.ListQuery;
import org.taskplan.server.core.ListResult;
import org.taskplan.server.core.Mutation;
import org.taskplan.server.core.Resource;
import org.taskplan.server.core.ResourceCodec;
import org.taskplan.server.core.ResourceKey;
import org.taskplan.server.core.ResourceStore;
import org.taskplan.server.store.StoreSupport;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * File backend (PRD-technical.md, "Alternative: file-based store"): the current state lives in memory and every write is
 * appended to a JSON Lines event log before it is acknowledged.
 *
 * <p>Layout: {@code <dataDir>/log/00000001.jsonl}, {@code 00000002.jsonl}, ... Each line is one record:
 * <ul>
 *   <li>{@code {"kind":"batch","events":[{"op":"ADDED","rev":5,"object":{...}}]}}: one atomic batch, one line, so a
 *       torn line never applies half a batch;
 *   <li>{@code {"kind":"counter","day":"2026-12-19","n":3}}: the day-id counter after an id was issued;
 *   <li>{@code {"kind":"compact","upTo":10}}: events at or below the revision were dropped from the watch history.
 * </ul>
 *
 * <p>Durability: a write returns only after its line is fsynced. A single syncer thread forces the log once for all
 * lines written since its last pass (group commit). Events are published to watchers only after they are durable, so
 * a watcher never sees a write that a crash could undo. Reads serve the in-memory state, which can already contain
 * writes that are still waiting for their fsync; those writes are not acknowledged yet.
 *
 * <p>Recovery: segments are replayed in order. A torn or unparseable last line of the last segment (a crash in the
 * middle of a write) is truncated with a warning; any other bad line fails the start. A {@code LOCK} file held for the
 * store's lifetime prevents two servers on one directory. Local disks only: network file systems are refused.
 *
 * <p>If an fsync or write fails, the store refuses further writes until it is reopened, because the in-memory state
 * may then be ahead of the log.
 */
public final class FileResourceStore implements ResourceStore, AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger(FileResourceStore.class);

    /** Default size at which the log rotates to a new segment. */
    public static final long DEFAULT_SEGMENT_BYTES = 64L << 20;

    static final String LOCK_FILE = "LOCK";
    static final String LOG_DIR = "log";

    private static final Pattern SEGMENT_NAME = Pattern.compile("\\d{8}\\.jsonl");
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final Clock clock;
    private final Path logDir;
    private final long segmentBytes;

    private final Object lock = new Object();
    private final Object publishLock = new Object();
    private final TreeMap<ResourceKey, Resource> objects = new TreeMap<>(StoreSupport.ORDER);
    private final List<Event> log = new ArrayList<>();
    private final Map<String, Long> dayCounters = new HashMap<>();
    private final List<Listener> listeners = new ArrayList<>();
    private final ArrayDeque<Ticket> queue = new ArrayDeque<>();

    private FileChannel lockChannel;
    private FileLock fileLock;
    private FileChannel segment;
    private int segmentNumber;
    private long segmentSize;
    private long revision; // guarded by lock
    private long compactedRevision; // guarded by lock
    private long durableRevision; // guarded by publishLock
    private IOException failure; // guarded by lock
    private boolean closed; // guarded by lock
    private final Thread syncer;

    /** A registered watch listener. */
    private static final class Listener {
        final Consumer<Event> consumer;

        Listener(Consumer<Event> consumer) {
            this.consumer = consumer;
        }
    }

    /** A written but not yet durable record; its caller waits on {@code durable}. */
    private static final class Ticket {
        final long revision;
        final List<Event> events;
        final FileChannel channel;
        final CompletableFuture<Void> durable = new CompletableFuture<>();

        Ticket(long revision, List<Event> events, FileChannel channel) {
            this.revision = revision;
            this.events = events;
            this.channel = channel;
        }

        void await() {
            try {
                durable.join();
            } catch (CompletionException e) {
                if (e.getCause() instanceof RuntimeException re) {
                    throw re;
                }
                throw e;
            }
        }
    }

    /** One replayed record. */
    private sealed interface LogRecord permits Batch, Counter, Compact {}

    private record Batch(List<Event> events) implements LogRecord {}

    private record Counter(String day, long n) implements LogRecord {}

    private record Compact(long upTo) implements LogRecord {}

    /**
     * Opens the store in {@code dataDir}, creating it when absent, and replays the log.
     *
     * @throws IllegalStateException when the directory is in use by another store, is on a network file system, or
     *     its log is corrupt
     * @throws UncheckedIOException when the directory cannot be read or written
     */
    public FileResourceStore(Path dataDir, Clock clock) {
        this(dataDir, clock, DEFAULT_SEGMENT_BYTES);
    }

    /** Same as {@link #FileResourceStore(Path, Clock)} with an explicit segment size. */
    public FileResourceStore(Path dataDir, Clock clock, long segmentBytes) {
        this.clock = clock;
        this.segmentBytes = segmentBytes;
        this.logDir = dataDir.resolve(LOG_DIR);
        try {
            Files.createDirectories(logDir);
            refuseNetworkFileSystem(dataDir);
            acquireLock(dataDir);
            recover();
            durableRevision = revision;
        } catch (IOException e) {
            release();
            throw new UncheckedIOException("cannot open file store in " + dataDir, e);
        } catch (RuntimeException e) {
            release();
            throw e;
        }
        syncer = new Thread(this::syncLoop, "taskplan-log-sync");
        syncer.setDaemon(true);
        syncer.start();
    }

    @Override
    public Optional<Resource> get(ResourceKey key) {
        synchronized (lock) {
            return Optional.ofNullable(StoreSupport.live(objects, key, clock.instant()));
        }
    }

    @Override
    public List<Resource> expired() {
        synchronized (lock) {
            return StoreSupport.expired(objects, clock.instant());
        }
    }

    @Override
    public ListResult list(ListQuery query) {
        synchronized (lock) {
            return StoreSupport.page(objects, query, clock.instant(), revision);
        }
    }

    @Override
    public List<Resource> commit(List<Mutation> mutations) {
        Ticket ticket;
        List<Resource> results;
        synchronized (lock) {
            checkUsable();
            StoreSupport.Plan plan = StoreSupport.plan(objects, mutations, revision, clock.instant());
            results = plan.results();
            if (plan.events().isEmpty()) {
                return results;
            }
            append(batchLine(plan.events()));
            for (Map.Entry<ResourceKey, Resource> change : plan.changes().entrySet()) {
                if (change.getValue() == null) {
                    objects.remove(change.getKey());
                } else {
                    objects.put(change.getKey(), change.getValue());
                }
            }
            log.addAll(plan.events());
            revision = plan.revision();
            ticket = enqueue(revision, plan.events());
        }
        ticket.await();
        return results;
    }

    @Override
    public long currentRevision() {
        synchronized (lock) {
            return revision;
        }
    }

    @Override
    public Subscription watch(long fromRevision, Consumer<Event> listener) {
        Listener registered = new Listener(listener);
        synchronized (publishLock) {
            List<Event> replay;
            synchronized (lock) {
                if (fromRevision < compactedRevision) {
                    throw new GoneException(
                            "revision " + fromRevision + " is compacted; oldest retained is " + compactedRevision);
                }
                replay = log.stream()
                        .filter(e -> e.version() > fromRevision && e.version() <= durableRevision)
                        .toList();
            }
            for (Event event : replay) {
                listener.accept(event);
            }
            listeners.add(registered);
        }
        return () -> {
            synchronized (publishLock) {
                listeners.remove(registered);
            }
        };
    }

    @Override
    public void compact(long upToRevision) {
        Ticket ticket;
        synchronized (lock) {
            checkUsable();
            if (upToRevision > revision) {
                throw new IllegalArgumentException("cannot compact beyond current revision " + revision);
            }
            append(compactLine(upToRevision));
            log.removeIf(event -> event.version() <= upToRevision);
            compactedRevision = Math.max(compactedRevision, upToRevision);
            ticket = enqueue(revision, List.of());
        }
        ticket.await();
    }

    @Override
    public String nextDayId(LocalDate day) {
        Ticket ticket;
        String id;
        synchronized (lock) {
            checkUsable();
            String prefix = day.toString();
            long n = dayCounters.getOrDefault(prefix, 0L) + 1;
            append(counterLine(prefix, n));
            dayCounters.put(prefix, n);
            ticket = enqueue(revision, List.of());
            id = prefix + ":" + n;
        }
        ticket.await();
        return id;
    }

    /**
     * Stops the syncer after it has made every accepted write durable, then releases the segment and the lock.
     * Further writes fail. Calling it twice is harmless.
     */
    @Override
    public void close() {
        synchronized (lock) {
            if (closed) {
                return;
            }
            closed = true;
            lock.notifyAll();
        }
        boolean interrupted = false;
        while (syncer.isAlive()) {
            try {
                syncer.join();
            } catch (InterruptedException e) {
                interrupted = true;
            }
        }
        if (interrupted) {
            Thread.currentThread().interrupt();
        }
        synchronized (lock) {
            release();
        }
    }

    // ---- writing ----------------------------------------------------------------------------------------------------

    private void checkUsable() {
        if (closed) {
            throw new IllegalStateException("file store is closed");
        }
        if (failure != null) {
            throw new UncheckedIOException("file store failed on an earlier write; restart the server", failure);
        }
    }

    /** Writes one record to the current segment, rotating first when it is full. Caller holds {@code lock}. */
    private void append(byte[] line) {
        if (segmentSize >= segmentBytes) {
            rotate();
        }
        try {
            ByteBuffer buffer = ByteBuffer.wrap(line);
            while (buffer.hasRemaining()) {
                segmentSize += segment.write(buffer);
            }
        } catch (IOException e) {
            throw fail(e);
        }
    }

    /** Forces and closes the full segment, then opens the next one. Caller holds {@code lock}. */
    private void rotate() {
        try {
            segment.force(true);
            segment.close();
            openSegment(segmentNumber + 1);
        } catch (IOException e) {
            throw fail(e);
        }
    }

    private UncheckedIOException fail(IOException e) {
        if (failure == null) {
            failure = e;
        }
        return new UncheckedIOException("log write failed; restart the server", e);
    }

    /** Queues a durable-wait for the record just written. Caller holds {@code lock}. */
    private Ticket enqueue(long rev, List<Event> events) {
        Ticket ticket = new Ticket(rev, events, segment);
        queue.add(ticket);
        lock.notifyAll();
        return ticket;
    }

    /**
     * The syncer: takes every queued record, fsyncs the segments they went to once, then publishes their events in
     * revision order and releases their callers.
     */
    private void syncLoop() {
        while (true) {
            List<Ticket> batch;
            IOException error;
            synchronized (lock) {
                while (queue.isEmpty() && !closed) {
                    waitQuietly();
                }
                if (queue.isEmpty()) {
                    return;
                }
                batch = List.copyOf(queue);
                queue.clear();
                error = failure;
            }
            if (error == null) {
                error = forceAll(batch);
            }
            if (error != null) {
                synchronized (lock) {
                    if (failure == null) {
                        failure = error;
                    }
                }
                UncheckedIOException cause = new UncheckedIOException("log write failed; restart the server", error);
                batch.forEach(t -> t.durable.completeExceptionally(cause));
                continue;
            }
            synchronized (publishLock) {
                for (Ticket ticket : batch) {
                    for (Event event : ticket.events) {
                        publish(event);
                    }
                    durableRevision = Math.max(durableRevision, ticket.revision);
                }
            }
            batch.forEach(t -> t.durable.complete(null));
        }
    }

    /**
     * Forces each distinct segment of the batch. A segment closed by rotation was forced just before it closed, so a
     * closed channel counts as durable.
     */
    private static IOException forceAll(List<Ticket> batch) {
        for (FileChannel channel : batch.stream().map(t -> t.channel).distinct().toList()) {
            try {
                channel.force(false);
            } catch (ClosedChannelException e) {
                // rotated after the write: already forced
            } catch (IOException e) {
                return e;
            }
        }
        return null;
    }

    /** Waits for new work or close. The caller holds {@code lock}; interrupts are ignored, close ends the loop. */
    private void waitQuietly() {
        try {
            lock.wait();
        } catch (InterruptedException ignored) {
            // the syncer only stops through close()
        }
    }

    private void publish(Event event) {
        for (Listener listener : List.copyOf(listeners)) {
            try {
                listener.consumer.accept(event);
            } catch (RuntimeException e) {
                LOG.warn(
                        "watch listener failed on {} at revision {}; it still received the event",
                        event.key(),
                        event.version(),
                        e);
            }
        }
    }

    // ---- files ------------------------------------------------------------------------------------------------------

    private static void refuseNetworkFileSystem(Path dataDir) throws IOException {
        FileStore store = Files.getFileStore(dataDir);
        String type = store.type();
        if (type.startsWith("nfs")
                || type.startsWith("cifs")
                || type.startsWith("smb")
                || type.startsWith("afs")
                || type.equals("9p")
                || type.contains("sshfs")) {
            throw new IllegalStateException("data dir " + dataDir + " is on a network file system (" + type
                    + "); the file store needs a local disk");
        }
    }

    private void acquireLock(Path dataDir) throws IOException {
        lockChannel = FileChannel.open(dataDir.resolve(LOCK_FILE), CREATE, WRITE);
        try {
            fileLock = lockChannel.tryLock();
        } catch (OverlappingFileLockException e) {
            fileLock = null;
        }
        if (fileLock == null) {
            throw new IllegalStateException("data dir " + dataDir + " is in use by another taskplan server");
        }
    }

    private void release() {
        try {
            if (segment != null && segment.isOpen()) {
                segment.force(true);
                segment.close();
            }
            if (fileLock != null && fileLock.isValid()) {
                fileLock.release();
            }
            if (lockChannel != null && lockChannel.isOpen()) {
                lockChannel.close();
            }
        } catch (IOException e) {
            LOG.warn("error while closing the file store in {}", logDir, e);
        }
    }

    private void openSegment(int number) throws IOException {
        segment = FileChannel.open(segmentPath(number), CREATE, WRITE, APPEND);
        segmentNumber = number;
        segmentSize = segment.size();
        try (FileChannel dir = FileChannel.open(logDir, READ)) {
            dir.force(true);
        } catch (IOException e) {
            LOG.debug("cannot fsync log directory {}", logDir, e);
        }
    }

    private Path segmentPath(int number) {
        return logDir.resolve(String.format("%08d.jsonl", number));
    }

    // ---- recovery ---------------------------------------------------------------------------------------------------

    private void recover() throws IOException {
        List<Path> segments;
        try (Stream<Path> files = Files.list(logDir)) {
            segments = files.filter(p ->
                            SEGMENT_NAME.matcher(p.getFileName().toString()).matches())
                    .sorted(Comparator.comparing(p -> p.getFileName().toString()))
                    .toList();
        }
        if (segments.isEmpty()) {
            openSegment(1);
            return;
        }
        for (int i = 0; i < segments.size(); i++) {
            replaySegment(segments.get(i), i == segments.size() - 1);
        }
        Path last = segments.getLast();
        openSegment(Integer.parseInt(last.getFileName().toString().substring(0, 8)));
    }

    private void replaySegment(Path path, boolean last) throws IOException {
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
                record = parse(Arrays.copyOfRange(bytes, pos, nl));
            } catch (RuntimeException e) {
                if (last && nl + 1 == bytes.length) {
                    truncateTail(path, pos, "unparseable last line");
                    return;
                }
                throw corrupt(path, "unparseable line at byte " + pos, e);
            }
            apply(record);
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

    private void truncateTail(Path path, long size, String reason) throws IOException {
        LOG.warn("truncating {} at byte {}: {}", path, size, reason);
        try (FileChannel channel = FileChannel.open(path, WRITE)) {
            channel.truncate(size);
            channel.force(true);
        }
    }

    private static IllegalStateException corrupt(Path path, String detail, Throwable cause) {
        return new IllegalStateException("corrupt event log " + path + ": " + detail, cause);
    }

    private void apply(LogRecord record) {
        switch (record) {
            case Batch batch -> {
                for (Event event : batch.events()) {
                    if (event.type() == EventType.DELETED) {
                        objects.remove(event.key());
                    } else {
                        objects.put(event.key(), event.object());
                    }
                    log.add(event);
                    revision = Math.max(revision, event.version());
                }
            }
            case Counter counter -> dayCounters.merge(counter.day(), counter.n(), Math::max);
            case Compact compact -> {
                log.removeIf(event -> event.version() <= compact.upTo());
                compactedRevision = Math.max(compactedRevision, compact.upTo());
            }
        }
    }

    private static LogRecord parse(byte[] line) {
        JsonNode root = JSON.readTree(line);
        String kind = root.get("kind").stringValue();
        return switch (kind) {
            case "batch" -> {
                List<Event> events = new ArrayList<>();
                for (JsonNode item : root.get("events")) {
                    EventType type = EventType.valueOf(item.get("op").stringValue());
                    long rev = item.get("rev").longValue();
                    Resource object = ResourceCodec.fromJson(JSON.writeValueAsBytes(item.get("object")));
                    events.add(new Event(type, ResourceKey.of(object), rev, object));
                }
                yield new Batch(events);
            }
            case "counter" ->
                new Counter(root.get("day").stringValue(), root.get("n").longValue());
            case "compact" -> new Compact(root.get("upTo").longValue());
            default -> throw new IllegalStateException("unknown record kind '" + kind + "'");
        };
    }

    // ---- record encoding --------------------------------------------------------------------------------------------

    private static byte[] batchLine(List<Event> events) {
        ObjectNode root = JSON.createObjectNode();
        root.put("kind", "batch");
        ArrayNode array = root.putArray("events");
        for (Event event : events) {
            ObjectNode item = array.addObject();
            item.put("op", event.type().name());
            item.put("rev", event.version());
            item.set("object", JSON.readTree(ResourceCodec.toJson(event.object())));
        }
        return line(root);
    }

    private static byte[] counterLine(String day, long n) {
        ObjectNode root = JSON.createObjectNode();
        root.put("kind", "counter");
        root.put("day", day);
        root.put("n", n);
        return line(root);
    }

    private static byte[] compactLine(long upTo) {
        ObjectNode root = JSON.createObjectNode();
        root.put("kind", "compact");
        root.put("upTo", upTo);
        return line(root);
    }

    private static byte[] line(JsonNode root) {
        return (JSON.writeValueAsString(root) + "\n").getBytes(StandardCharsets.UTF_8);
    }
}
