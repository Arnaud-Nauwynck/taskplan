package org.taskplan.server.store.file;

import static java.nio.file.StandardOpenOption.APPEND;
import static java.nio.file.StandardOpenOption.CREATE;
import static java.nio.file.StandardOpenOption.READ;
import static java.nio.file.StandardOpenOption.TRUNCATE_EXISTING;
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
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.FileTime;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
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
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.taskplan.server.core.ApiExceptions.GoneException;
import org.taskplan.server.core.AuditPage;
import org.taskplan.server.core.AuditQuery;
import org.taskplan.server.core.AuditRecord;
import org.taskplan.server.core.Event;
import org.taskplan.server.core.Event.EventType;
import org.taskplan.server.core.ListQuery;
import org.taskplan.server.core.ListResult;
import org.taskplan.server.core.Mutation;
import org.taskplan.server.core.Resource;
import org.taskplan.server.core.ResourceCodec;
import org.taskplan.server.core.ResourceKey;
import org.taskplan.server.core.ResourceStore;
import org.taskplan.server.core.TypeDefinition;
import org.taskplan.server.store.StoreSupport;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * File backend (PRD-technical.md, "Alternative: file-based store"): the current state lives in memory and every write is
 * appended to a JSON Lines event log before it is acknowledged. Periodic snapshots bound the replay time and let old log
 * segments be dropped.
 *
 * <p>Layout under {@code dataDir}:
 * <ul>
 *   <li>{@code log/00000001.jsonl}, {@code 00000002.jsonl}, ...: the event log. Each line is one record:
 *       <ul>
 *         <li>{@code {"kind":"batch","events":[{"op":"ADDED","rev":5,"object":{...}}]}}: one atomic batch, one line, so a
 *             torn line never applies half a batch;
 *         <li>{@code {"kind":"counter","day":"2026-12-19","n":3}}: the day-id counter after an id was issued;
 *         <li>{@code {"kind":"compact","upTo":10}}: events at or below the revision were dropped from the watch history.
 *       </ul>
 *   <li>{@code snapshot-000000000042.json}: the full state at revision 42, with the day counters, the compacted
 *       revision and the log segment that was current when the snapshot was taken. Written to a temporary file, fsynced
 *       and renamed, so a snapshot file is either complete or absent. Only the two newest snapshots are kept.
 * </ul>
 *
 * <p>Durability: a write returns only after its line is fsynced. A single syncer thread forces the log once for all
 * lines written since its last pass (group commit). Events are published to watchers only after they are durable, so
 * a watcher never sees a write that a crash could undo. Reads serve the in-memory state, which can already contain
 * writes that are still waiting for their fsync; those writes are not acknowledged yet.
 *
 * <p>Snapshots: a snapshot captures the state under the lock, then waits for the log to be durable up to that point
 * (a barrier), then serializes and writes the file without holding the lock, so writers are only paused for the copy of
 * the object map. Snapshots run on a background thread every {@link Options#snapshotEveryWrites()} writes, and on
 * close when {@link Options#snapshotOnClose()} is set.
 *
 * <p>Retention: after a snapshot is written, log segments are deleted only when (a) they are older than the second-newest
 * snapshot's segment, so the older snapshot can still be replayed if the newest one is corrupt, and (b) they fall outside
 * every configured retention window (revision count and/or age). Before deleting, a {@code compact} record is made
 * durable so that a restart never serves a watch that would silently skip the dropped history; watches from before it
 * get {@link GoneException}.
 *
 * <p>Recovery: the newest valid snapshot is loaded (a corrupt one is skipped with a warning, falling back to the previous
 * one), then the log segments are replayed in order; records at or below the snapshot revision only restore watch history.
 * A torn or unparseable last line of the last segment (a crash in the middle of a write) is truncated with a warning; any
 * other bad line fails the start. A {@code LOCK} file held for the store's lifetime prevents two servers on one
 * directory. Local disks only: network file systems are refused.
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
    static final int SNAPSHOT_FORMAT = 1;
    /** Snapshots kept on disk; the older one is the fallback and the coverage bound for log deletion. */
    static final int SNAPSHOTS_KEPT = 2;

    private static final Pattern SEGMENT_NAME = Pattern.compile("\\d{8}\\.jsonl");
    private static final Pattern SNAPSHOT_NAME = Pattern.compile("snapshot-(\\d{12})\\.json");
    private static final Pattern SNAPSHOT_TEMP_NAME = Pattern.compile("snapshot-\\d{12}\\.json\\.tmp");
    private static final JsonMapper JSON = JsonMapper.builder().build();

    /**
     * Tuning of the file backend.
     *
     * @param segmentBytes size at which a log segment rotates
     * @param snapshotEveryWrites take a background snapshot after this many log records; 0 disables it
     * @param snapshotOnClose take a snapshot when the store closes, if anything was written since the last one
     * @param retainRevisions keep log segments holding the last N revisions for watches; 0 disables this criterion
     * @param retainTime keep log segments modified within this duration; null disables this criterion. When both
     *     criteria are enabled, a segment is deleted only when it is outside both
     * @param archiveHook called with the path of each segment just before it is deleted (the hook point for archiving
     *     closed tasks); null for none
     */
    public record Options(
            long segmentBytes,
            long snapshotEveryWrites,
            boolean snapshotOnClose,
            long retainRevisions,
            Duration retainTime,
            Consumer<Path> archiveHook) {

        public Options {
            if (segmentBytes <= 0) {
                throw new IllegalArgumentException("segmentBytes must be positive");
            }
            if (snapshotEveryWrites < 0 || retainRevisions < 0) {
                throw new IllegalArgumentException("counts must not be negative");
            }
            if (retainTime != null && retainTime.isNegative()) {
                throw new IllegalArgumentException("retainTime must not be negative");
            }
        }

        /** Log only: no snapshots, no deletion of log segments. The behaviour of the plain constructors. */
        public static Options logOnly(long segmentBytes) {
            return new Options(segmentBytes, 0, false, 0, null, null);
        }

        /** Snapshots every 10000 records and on close; keeps the last 100000 revisions of watch history. */
        public static Options defaults() {
            return new Options(DEFAULT_SEGMENT_BYTES, 10_000, true, 100_000, null, null);
        }
    }

    private final Clock clock;
    private final Options options;
    private final Path dataDir;
    private final Path logDir;
    private final Path auditDir;

    private final Object lock = new Object();
    private final Object publishLock = new Object();
    private final Object snapshotLock = new Object();
    private final TreeMap<ResourceKey, Resource> objects = new TreeMap<>(StoreSupport.ORDER);
    /** Indexes over {@code objects}: every change of {@code objects} is applied to it too. Guarded by {@code lock}. */
    private final ResourceIndex index = new ResourceIndex();
    /** The audit log, in revision order, mirrored from the audit files. Guarded by {@code lock}. */
    private final List<AuditRecord> audit = new ArrayList<>();

    private final List<Event> log = new ArrayList<>();
    private final Map<String, Long> dayCounters = new HashMap<>();
    private final List<Listener> listeners = new ArrayList<>();
    private final ArrayDeque<Ticket> queue = new ArrayDeque<>();
    /** Revision at the end of each closed segment (the current one once rotated): an upper bound of its events. */
    private final TreeMap<Integer, Long> segmentRevisions = new TreeMap<>(); // guarded by lock

    private final ExecutorService snapshotExecutor = Executors.newSingleThreadExecutor(r -> {
        Thread thread = new Thread(r, "taskplan-snapshot");
        thread.setDaemon(true);
        return thread;
    });

    private FileChannel lockChannel;
    private FileLock fileLock;
    private FileChannel segment;
    private int segmentNumber;
    private long segmentSize;
    private long revision; // guarded by lock
    private long compactedRevision; // guarded by lock
    private long durableRevision; // guarded by publishLock
    private long lastSnapshotRevision; // guarded by lock
    private long appendsSinceSnapshot; // guarded by lock
    private boolean snapshotScheduled; // guarded by lock
    private IOException failure; // guarded by lock
    private boolean closed; // guarded by lock
    private long baseRevision; // set during recovery only: state at or below it came from the snapshot
    private long replayedRecords; // set during recovery only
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

    /** A snapshot file found on disk, by the revision in its name. */
    private record SnapshotFile(long revision, Path path) {}

    /** A loaded, validated snapshot. */
    private record Snapshot(
            long revision,
            int segment,
            long compactedRevision,
            Map<String, Long> dayCounters,
            Map<ResourceKey, Resource> objects) {}

    /** The state copied under the lock for one snapshot. */
    private record Capture(
            long revision,
            int segment,
            long compactedRevision,
            long appends,
            List<Resource> objects,
            Map<String, Long> dayCounters) {}

    /**
     * Opens the store in {@code dataDir} with log only (no snapshots), creating it when absent, and replays the log.
     *
     * @throws IllegalStateException when the directory is in use by another store, is on a network file system, or
     *     its log is corrupt
     * @throws UncheckedIOException when the directory cannot be read or written
     */
    public FileResourceStore(Path dataDir, Clock clock) {
        this(dataDir, clock, Options.logOnly(DEFAULT_SEGMENT_BYTES));
    }

    /** Same as {@link #FileResourceStore(Path, Clock)} with an explicit segment size. */
    public FileResourceStore(Path dataDir, Clock clock, long segmentBytes) {
        this(dataDir, clock, Options.logOnly(segmentBytes));
    }

    /** Opens the store with the given tuning; see {@link Options}. Same failure modes as the plain constructor. */
    public FileResourceStore(Path dataDir, Clock clock, Options options) {
        this.clock = clock;
        this.options = options;
        this.dataDir = dataDir;
        this.logDir = dataDir.resolve(LOG_DIR);
        this.auditDir = dataDir.resolve(AuditFiles.AUDIT_DIR);
        try {
            Files.createDirectories(logDir);
            refuseNetworkFileSystem(dataDir);
            acquireLock(dataDir);
            recover();
            audit.addAll(AuditFiles.readAll(auditDir));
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
    public Optional<Resource> expiredUnder(ResourceKey key) {
        synchronized (lock) {
            return Optional.ofNullable(StoreSupport.expiredAt(objects, key, clock.instant()));
        }
    }

    @Override
    public ListResult list(ListQuery query) {
        synchronized (lock) {
            return StoreSupport.page(objects, query, clock.instant(), revision, index.candidates(query));
        }
    }

    @Override
    public List<Resource> withId(String type, String id) {
        synchronized (lock) {
            Instant now = clock.instant();
            List<Resource> found = new ArrayList<>();
            for (ResourceKey key : index.withId(type, id)) {
                Resource live = StoreSupport.live(objects, key, now);
                if (live != null) {
                    found.add(live);
                }
            }
            return found;
        }
    }

    @Override
    public void declareIndexes(TypeDefinition definition) {
        synchronized (lock) {
            index.declare(definition, objects.values());
        }
    }

    @Override
    public void dropIndexes(String type) {
        synchronized (lock) {
            index.drop(type);
        }
    }

    /**
     * The live resources whose declared reference {@code field} of {@code type} holds {@code targetId}, in storage order.
     * The field must be declared in the type's {@code references}; an undeclared field has no index and yields none.
     */
    public List<Resource> referrers(String type, String field, String targetId) {
        synchronized (lock) {
            Instant now = clock.instant();
            List<Resource> found = new ArrayList<>();
            for (ResourceKey key : index.referrers(type, field, targetId)) {
                Resource resource = StoreSupport.live(objects, key, now);
                if (resource != null) {
                    found.add(resource);
                }
            }
            found.sort((a, b) -> StoreSupport.ORDER.compare(ResourceKey.of(a), ResourceKey.of(b)));
            return found;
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
            appendAudit(plan.audit());
            for (Map.Entry<ResourceKey, Resource> change : plan.changes().entrySet()) {
                Resource previous = change.getValue() == null
                        ? objects.remove(change.getKey())
                        : objects.put(change.getKey(), change.getValue());
                if (previous != null) {
                    index.remove(previous);
                }
                if (change.getValue() != null) {
                    index.add(change.getValue());
                }
            }
            log.addAll(plan.events());
            revision = plan.revision();
            ticket = enqueue(revision, plan.events());
            scheduleSnapshotIfDue();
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
    public AuditPage audit(AuditQuery query) {
        synchronized (lock) {
            return StoreSupport.audit(audit, query);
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
     * Writes a snapshot of the current state and then drops the log segments that the retention rules allow. Returns
     * without writing when nothing was appended since the last snapshot. Writers are not blocked while the file is
     * written. Snapshots are serialized: a concurrent call waits for the running one.
     *
     * @return the revision the newest snapshot covers after this call; a copy of the directory taken afterwards restores at
     *     least this revision
     * @throws UncheckedIOException when the snapshot file cannot be written; the log is unaffected
     */
    @Override
    public long snapshot() {
        synchronized (snapshotLock) {
            Capture capture;
            Ticket barrier;
            synchronized (lock) {
                checkUsable();
                if (appendsSinceSnapshot == 0) {
                    return revision;
                }
                capture = new Capture(
                        revision,
                        segmentNumber,
                        compactedRevision,
                        appendsSinceSnapshot,
                        new ArrayList<>(objects.values()),
                        Map.copyOf(dayCounters));
                // every line behind the capture must be durable before the file claims to cover it
                barrier = enqueue(revision, List.of());
            }
            barrier.await();
            writeSnapshotFile(capture);
            synchronized (lock) {
                appendsSinceSnapshot -= capture.appends();
                lastSnapshotRevision = capture.revision();
            }
            pruneLog();
            return capture.revision();
        }
    }

    /**
     * Stops the background snapshots, takes a final snapshot when enabled and something was written since the last one,
     * then stops the syncer after it has made every accepted write durable and releases the segment and the lock.
     * Further writes fail. Calling it twice is harmless.
     */
    @Override
    public void close() {
        synchronized (lock) {
            if (closed) {
                return;
            }
        }
        snapshotExecutor.shutdown();
        awaitSnapshotExecutor();
        if (options.snapshotOnClose()) {
            try {
                snapshot();
            } catch (RuntimeException e) {
                LOG.warn("snapshot on close failed; the log still holds every acknowledged write", e);
            }
        }
        boolean interrupted = false;
        synchronized (lock) {
            if (closed) {
                return;
            }
            closed = true;
            lock.notifyAll();
        }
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

    private void awaitSnapshotExecutor() {
        boolean interrupted = false;
        while (!snapshotExecutor.isTerminated()) {
            try {
                snapshotExecutor.awaitTermination(1, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                interrupted = true;
            }
        }
        if (interrupted) {
            Thread.currentThread().interrupt();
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
        if (segmentSize >= options.segmentBytes()) {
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
        appendsSinceSnapshot++;
    }

    /**
     * Writes the audit records of a batch to the audit files and keeps them in memory. Caller holds {@code lock}, after the
     * batch's log line was written. The batch and its audit records are written in the same pass under the lock, but are
     * two appends: a crash between them can leave a batch without its audit records.
     */
    private void appendAudit(List<AuditRecord> records) {
        try {
            AuditFiles.append(auditDir, records);
        } catch (IOException e) {
            throw fail(e);
        }
        audit.addAll(records);
    }

    /** Forces and closes the full segment, then opens the next one. Caller holds {@code lock}. */
    private void rotate() {
        try {
            segment.force(true);
            segment.close();
            segmentRevisions.put(segmentNumber, revision);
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

    /** Starts a background snapshot when enough records were written. Caller holds {@code lock}. */
    private void scheduleSnapshotIfDue() {
        if (options.snapshotEveryWrites() == 0
                || snapshotScheduled
                || appendsSinceSnapshot < options.snapshotEveryWrites()) {
            return;
        }
        snapshotScheduled = true;
        try {
            snapshotExecutor.execute(this::snapshotInBackground);
        } catch (RejectedExecutionException e) {
            snapshotScheduled = false; // closing: the final snapshot, if any, is taken by close()
        }
    }

    private void snapshotInBackground() {
        try {
            snapshot();
        } catch (RuntimeException e) {
            LOG.warn("background snapshot failed; the log still holds every acknowledged write", e);
        } finally {
            synchronized (lock) {
                snapshotScheduled = false;
            }
        }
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

    // ---- snapshots and retention ------------------------------------------------------------------------------------

    private void writeSnapshotFile(Capture capture) {
        Path path = snapshotPath(capture.revision());
        Path temp = path.resolveSibling(path.getFileName() + ".tmp");
        try {
            try (FileChannel channel = FileChannel.open(temp, CREATE, TRUNCATE_EXISTING, WRITE)) {
                ByteBuffer buffer = ByteBuffer.wrap(snapshotBytes(capture));
                while (buffer.hasRemaining()) {
                    channel.write(buffer);
                }
                channel.force(true);
            }
            Files.move(temp, path, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            fsyncDirectory(dataDir);
        } catch (IOException e) {
            try {
                Files.deleteIfExists(temp);
            } catch (IOException suppressed) {
                e.addSuppressed(suppressed);
            }
            throw new UncheckedIOException("cannot write snapshot " + path, e);
        }
    }

    private static byte[] snapshotBytes(Capture capture) {
        ObjectNode header = JSON.createObjectNode();
        header.put("format", SNAPSHOT_FORMAT);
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

    /** Loads and validates a snapshot file; throws when it is incomplete or inconsistent with its name. */
    private static Snapshot readSnapshot(Path path, long expectedRevision) throws IOException {
        JsonNode root = JSON.readTree(Files.readAllBytes(path));
        if (root == null || !root.isObject()) {
            throw new IllegalStateException("snapshot " + path + " is not a JSON object");
        }
        if (root.get("format") == null || root.get("format").intValue() != SNAPSHOT_FORMAT) {
            throw new IllegalStateException("snapshot " + path + " has an unsupported format");
        }
        long revision = root.get("revision").longValue();
        if (revision != expectedRevision) {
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

    /** Snapshot files on disk, newest first. */
    private List<SnapshotFile> listSnapshots() {
        try (Stream<Path> files = Files.list(dataDir)) {
            return files.map(p -> {
                        var matcher = SNAPSHOT_NAME.matcher(p.getFileName().toString());
                        return matcher.matches() ? new SnapshotFile(Long.parseLong(matcher.group(1)), p) : null;
                    })
                    .filter(f -> f != null)
                    .sorted(Comparator.comparingLong(SnapshotFile::revision).reversed())
                    .toList();
        } catch (IOException e) {
            throw new UncheckedIOException("cannot list snapshots in " + dataDir, e);
        }
    }

    /**
     * Deletes the log segments that are covered by the second-newest snapshot and outside every retention window, then
     * makes the new watch floor durable before deleting. Caller holds {@code snapshotLock}.
     */
    private void pruneLog() {
        List<SnapshotFile> snapshots = listSnapshots();
        for (SnapshotFile old : snapshots.subList(Math.min(SNAPSHOTS_KEPT, snapshots.size()), snapshots.size())) {
            try {
                Files.deleteIfExists(old.path());
            } catch (IOException e) {
                LOG.warn("cannot delete old snapshot {}", old.path(), e);
            }
        }
        if (snapshots.size() < SNAPSHOTS_KEPT) {
            return;
        }
        int coverSegment;
        try {
            coverSegment = readSnapshot(
                            snapshots.get(SNAPSHOTS_KEPT - 1).path(),
                            snapshots.get(SNAPSHOTS_KEPT - 1).revision())
                    .segment();
        } catch (IOException | RuntimeException e) {
            LOG.warn("second-newest snapshot is unreadable; keeping every log segment", e);
            return;
        }
        TreeMap<Integer, Long> stamps;
        long now;
        int current;
        synchronized (lock) {
            if (closed) {
                return;
            }
            stamps = new TreeMap<>(segmentRevisions);
            now = revision;
            current = segmentNumber;
        }
        List<Integer> victims = new ArrayList<>();
        long watchFloor = compactedRevision;
        for (Map.Entry<Integer, Long> stamp : stamps.entrySet()) {
            int number = stamp.getKey();
            if (number >= coverSegment || number >= current || !outsideRetention(number, stamp.getValue(), now)) {
                break; // deletable segments form a prefix: stop at the first one to keep
            }
            victims.add(number);
            watchFloor = Math.max(watchFloor, stamp.getValue());
        }
        if (victims.isEmpty()) {
            return;
        }
        Ticket durable;
        synchronized (lock) {
            checkUsable();
            long floor = watchFloor;
            if (floor > compactedRevision) {
                append(compactLine(floor));
                compactedRevision = floor;
                log.removeIf(event -> event.version() <= floor);
            }
            durable = enqueue(revision, List.of());
        }
        durable.await();
        for (int number : victims) {
            Path path = segmentPath(number);
            if (options.archiveHook() != null) {
                options.archiveHook().accept(path);
            }
            try {
                Files.deleteIfExists(path);
                synchronized (lock) {
                    segmentRevisions.remove(number);
                }
            } catch (IOException e) {
                LOG.warn("cannot delete log segment {}; it is kept and retried after the next snapshot", path, e);
                return;
            }
        }
        try {
            fsyncDirectory(logDir);
        } catch (IOException e) {
            LOG.debug("cannot fsync log directory {}", logDir, e);
        }
    }

    /**
     * True when the segment is outside every enabled retention criterion. A segment with no criteria enabled is never
     * outside retention.
     */
    private boolean outsideRetention(int number, long stampRevision, long currentRevision) {
        boolean enabled = false;
        boolean outside = true;
        if (options.retainRevisions() > 0) {
            enabled = true;
            outside &= stampRevision <= currentRevision - options.retainRevisions();
        }
        if (options.retainTime() != null) {
            enabled = true;
            try {
                FileTime modified = Files.getLastModifiedTime(segmentPath(number));
                outside &= modified.toInstant().isBefore(clock.instant().minus(options.retainTime()));
            } catch (IOException e) {
                return false; // unknown age: keep it
            }
        }
        return enabled && outside;
    }

    private Path snapshotPath(long rev) {
        return dataDir.resolve(String.format("snapshot-%012d.json", rev));
    }

    private static void fsyncDirectory(Path dir) throws IOException {
        try (FileChannel channel = FileChannel.open(dir, READ)) {
            channel.force(true);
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
        try {
            fsyncDirectory(logDir);
        } catch (IOException e) {
            LOG.debug("cannot fsync log directory {}", logDir, e);
        }
    }

    private Path segmentPath(int number) {
        return logDir.resolve(String.format("%08d.jsonl", number));
    }

    private List<Path> listSegments() throws IOException {
        try (Stream<Path> files = Files.list(logDir)) {
            return files.filter(p ->
                            SEGMENT_NAME.matcher(p.getFileName().toString()).matches())
                    .sorted(Comparator.comparing(p -> p.getFileName().toString()))
                    .toList();
        }
    }

    private static int segmentNumber(Path path) {
        return Integer.parseInt(path.getFileName().toString().substring(0, 8));
    }

    // ---- recovery ---------------------------------------------------------------------------------------------------

    private void recover() throws IOException {
        try (Stream<Path> files = Files.list(dataDir)) {
            for (Path p : files.filter(p -> SNAPSHOT_TEMP_NAME
                            .matcher(p.getFileName().toString())
                            .matches())
                    .toList()) {
                LOG.warn("removing unfinished snapshot {}", p);
                Files.deleteIfExists(p);
            }
        }
        Snapshot base = loadNewestValidSnapshot();
        List<Path> segments = listSegments();
        if (base == null) {
            if (!segments.isEmpty() && segmentNumber(segments.getFirst()) != 1) {
                throw corrupt(
                        logDir,
                        "log starts at segment " + segmentNumber(segments.getFirst())
                                + " but no valid snapshot covers the earlier segments",
                        null);
            }
        } else {
            revision = base.revision();
            compactedRevision = base.compactedRevision();
            base.objects().forEach((key, resource) -> {
                objects.put(key, resource);
                index.add(resource);
            });
            base.dayCounters().forEach(dayCounters::put);
            baseRevision = base.revision();
            lastSnapshotRevision = base.revision();
        }
        if (segments.isEmpty()) {
            openSegment(base == null ? 1 : base.segment());
            return;
        }
        for (Path segment : segments) {
            replaySegment(segment, segment == segments.getLast());
            segmentRevisions.put(segmentNumber(segment), revision);
        }
        openSegment(segmentNumber(segments.getLast()));
        appendsSinceSnapshot = replayedRecords;
    }

    /** The newest snapshot that loads and validates; corrupt ones are skipped with a warning. */
    private Snapshot loadNewestValidSnapshot() {
        for (SnapshotFile file : listSnapshots()) {
            try {
                return readSnapshot(file.path(), file.revision());
            } catch (IOException | RuntimeException e) {
                LOG.warn("ignoring unreadable snapshot {}: {}", file.path(), e.getMessage());
            }
        }
        return null;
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

    /**
     * Applies one replayed record. Events at or below the snapshot revision are already in the state and only restore
     * the watch history; events at or below the compacted revision are dropped from it, as they were before the restart.
     */
    private void apply(LogRecord record) {
        replayedRecords++;
        switch (record) {
            case Batch batch -> {
                for (Event event : batch.events()) {
                    if (event.version() > baseRevision) {
                        Resource previous = event.type() == EventType.DELETED
                                ? objects.remove(event.key())
                                : objects.put(event.key(), event.object());
                        if (previous != null) {
                            index.remove(previous);
                        }
                        if (event.type() != EventType.DELETED) {
                            index.add(event.object());
                        }
                    }
                    if (event.version() > compactedRevision) {
                        log.add(event);
                    }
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
                    Map<String, String> previousLabels = null;
                    JsonNode labels = item.get("previousLabels"); // absent in logs written before it existed
                    if (labels != null) {
                        previousLabels = new HashMap<>();
                        for (Map.Entry<String, JsonNode> label : labels.properties()) {
                            previousLabels.put(label.getKey(), label.getValue().stringValue());
                        }
                    }
                    events.add(new Event(type, ResourceKey.of(object), rev, object, previousLabels));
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
            if (event.previousLabels() != null) {
                ObjectNode labels = item.putObject("previousLabels");
                event.previousLabels().forEach(labels::put);
            }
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
