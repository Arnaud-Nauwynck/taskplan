package org.taskplan.server.store.file;

import static java.nio.file.StandardOpenOption.CREATE;
import static java.nio.file.StandardOpenOption.WRITE;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.FileStore;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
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
import org.taskplan.server.core.ResourceKey;
import org.taskplan.server.core.ResourceStore;
import org.taskplan.server.core.TypeDefinition;
import org.taskplan.server.store.StoreSupport;

/**
 * File backend (PRD-technical.md, "Alternative: file-based store"): the current state lives in memory and every write is
 * appended to a JSON Lines event log before it is acknowledged. Periodic snapshots bound the replay time and let old log
 * segments be dropped.
 *
 * <p>This class holds the state and the order of operations. The parts are {@link EventLog} (segment files),
 * {@link LogRecord} (their lines), {@link SnapshotFiles}, {@link LogRetention}, {@link GroupCommitSyncer} (fsync,
 * pending writes, failure) and {@link WatchHistory} (events and listeners).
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
 * <p>Lock discipline. There are three monitors, always taken in this order when nested:
 * <ol>
 *   <li>{@code snapshotLock}: one snapshot and pruning at a time;
 *   <li>{@code publishLock}: the watch listeners and the publication of events, so that a new watch gets its replay and
 *       then every later event, without gap or duplicate;
 *   <li>{@code lock}: everything else (state, index, audit, event history, log files, sync queue, failure).
 * </ol>
 * Never take {@code publishLock} while holding {@code lock}, and never wait for durability while holding {@code lock}:
 * the syncer needs both. A snapshot waits for its barrier holding {@code snapshotLock} only.
 *
 * <p>Durability: a write returns only after its line is fsynced. A single syncer thread forces the log once for all
 * lines written since its last pass (group commit). Events are published to watchers only after they are durable, so
 * a watcher never sees a write that a crash could undo. The in-memory state can already contain writes that are still
 * waiting for their fsync, so a read whose answer involves such a write (the resource itself for a lookup by key, any
 * resource of the type for a list) returns only once the write is durable, and fails when the fsync fails. Reads made
 * inside a commit guard or a watch listener do not wait: a guard must see every accepted write to keep its check atomic,
 * and waiting there would deadlock the syncer.
 *
 * <p>Snapshots: a snapshot captures the state under the lock, then waits for the log to be durable up to that point
 * (a barrier), then serializes and writes the file without holding the lock, so writers are only paused for the copy of
 * the object map. Snapshots run on a background thread every {@link Options#snapshotEveryWrites()} writes, and on
 * close when {@link Options#snapshotOnClose()} is set.
 *
 * <p>Retention: after a snapshot is written, log segments are deleted only when (a) they are older than the second-newest
 * snapshot's segment, so the older snapshot can still be replayed if the newest one is corrupt, and (b) they fall outside
 * a configured retention window (revision count or age, whichever is reached first). Before deleting, a {@code compact}
 * record is made durable so that a restart never serves a watch that would silently skip the dropped history; watches from before it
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

    /** Default number of log records between two background snapshots. */
    public static final long DEFAULT_SNAPSHOT_EVERY_WRITES = 10_000;

    /** Default number of revisions of watch history kept (PRD.md, Retention). */
    public static final long DEFAULT_RETAIN_REVISIONS = 10_000_000;

    /** Default age of watch history kept (PRD.md, Retention). */
    public static final Duration DEFAULT_RETAIN_TIME = Duration.ofHours(24);

    static final String LOCK_FILE = "LOCK";
    static final String LOG_DIR = "log";
    /** Snapshots kept on disk; the older one is the fallback and the coverage bound for log deletion. */
    static final int SNAPSHOTS_KEPT = 2;

    /**
     * Tuning of the file backend.
     *
     * @param segmentBytes size at which a log segment rotates
     * @param snapshotEveryWrites take a background snapshot after this many log records; 0 disables it
     * @param snapshotOnClose take a snapshot when the store closes, if anything was written since the last one
     * @param retainRevisions keep log segments holding the last N revisions for watches; 0 disables this criterion
     * @param retainTime keep log segments modified within this duration; null disables this criterion. When both
     *     criteria are enabled, a segment is deleted as soon as it is outside one of them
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

        /**
         * The production tuning: snapshots every 10000 records and on close; keeps 24 h of watch history, at most 10
         * million revisions.
         */
        public static Options defaults() {
            return new Options(
                    DEFAULT_SEGMENT_BYTES,
                    DEFAULT_SNAPSHOT_EVERY_WRITES,
                    true,
                    DEFAULT_RETAIN_REVISIONS,
                    DEFAULT_RETAIN_TIME,
                    null);
        }
    }

    private final Clock clock;
    private final Options options;
    private final Path dataDir;
    private final Path auditDir;

    private final Object lock = new Object();
    private final Object publishLock = new Object();
    private final Object snapshotLock = new Object();
    private final TreeMap<ResourceKey, Resource> objects = new TreeMap<>(StoreSupport.ORDER);
    /** Indexes over {@code objects}: every change of {@code objects} is applied to it too. Guarded by {@code lock}. */
    private final ResourceIndex index = new ResourceIndex();
    /** The audit log, in revision order, mirrored from the audit files. Guarded by {@code lock}. */
    private final List<AuditRecord> audit = new ArrayList<>();

    private final Map<String, Long> dayCounters = new HashMap<>();
    private final EventLog eventLog;
    private final SnapshotFiles snapshots;
    private final LogRetention retention;
    private final WatchHistory history = new WatchHistory();
    private final GroupCommitSyncer syncer = new GroupCommitSyncer(lock, publishLock, history::publish);

    private final ExecutorService snapshotExecutor = Executors.newSingleThreadExecutor(r -> {
        Thread thread = new Thread(r, "taskplan-snapshot");
        thread.setDaemon(true);
        return thread;
    });

    private FileChannel lockChannel;
    private FileLock fileLock;
    private long revision; // guarded by lock
    private long appendsSinceSnapshot; // guarded by lock
    private boolean snapshotScheduled; // guarded by lock
    private boolean guarding; // guarded by lock: a commit guard is running
    private boolean closed; // guarded by lock
    private long baseRevision; // set during recovery only: state at or below it came from the snapshot
    private long replayedRecords; // set during recovery only
    private long replayedUpTo; // set during recovery only: the newest event revision replayed so far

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
        this.auditDir = dataDir.resolve(AuditFiles.AUDIT_DIR);
        Path logDir = dataDir.resolve(LOG_DIR);
        this.eventLog = new EventLog(logDir, options.segmentBytes());
        this.snapshots = new SnapshotFiles(dataDir);
        this.retention = new LogRetention(options.retainRevisions(), options.retainTime(), clock);
        try {
            Files.createDirectories(logDir);
            refuseNetworkFileSystem(dataDir);
            acquireLock(dataDir);
            recover(logDir);
            audit.addAll(AuditFiles.readAll(auditDir));
        } catch (IOException e) {
            release();
            throw new UncheckedIOException("cannot open file store in " + dataDir, e);
        } catch (RuntimeException e) {
            release();
            throw e;
        }
        syncer.start(revision);
    }

    // ---- reads ------------------------------------------------------------------------------------------------------

    @Override
    public Optional<Resource> get(ResourceKey key) {
        GroupCommitSyncer.Ticket pending;
        Optional<Resource> found;
        synchronized (lock) {
            found = Optional.ofNullable(StoreSupport.live(objects, key, clock.instant()));
            pending = syncer.pending(key);
        }
        awaitDurable(pending);
        return found;
    }

    @Override
    public List<Resource> expired() {
        GroupCommitSyncer.Ticket pending;
        List<Resource> found;
        synchronized (lock) {
            found = StoreSupport.expired(objects, clock.instant());
            pending = syncer.latestPending();
        }
        awaitDurable(pending);
        return found;
    }

    @Override
    public Optional<Resource> expiredUnder(ResourceKey key) {
        GroupCommitSyncer.Ticket pending;
        Optional<Resource> found;
        synchronized (lock) {
            found = Optional.ofNullable(StoreSupport.expiredAt(objects, key, clock.instant()));
            pending = syncer.pending(key);
        }
        awaitDurable(pending);
        return found;
    }

    @Override
    public ListResult list(ListQuery query) {
        GroupCommitSyncer.Ticket pending;
        ListResult result;
        synchronized (lock) {
            pending = syncer.pending(query.type());
            // with nothing pending, no event of this type is newer than the durable revision
            long at = mustNotWait() ? revision : pending == null ? syncer.durableRevision() : pending.revision();
            result = StoreSupport.page(objects, query, clock.instant(), at, index.candidates(query));
        }
        awaitDurable(pending);
        return result;
    }

    @Override
    public List<Resource> withId(String type, String id) {
        GroupCommitSyncer.Ticket pending;
        List<Resource> found = new ArrayList<>();
        synchronized (lock) {
            Instant now = clock.instant();
            for (ResourceKey key : index.withId(type, id)) {
                Resource live = StoreSupport.live(objects, key, now);
                if (live != null) {
                    found.add(live);
                }
            }
            pending = syncer.pending(type);
        }
        awaitDurable(pending);
        return found;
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
        GroupCommitSyncer.Ticket pending;
        List<Resource> found = new ArrayList<>();
        synchronized (lock) {
            Instant now = clock.instant();
            for (ResourceKey key : index.referrers(type, field, targetId)) {
                Resource resource = StoreSupport.live(objects, key, now);
                if (resource != null) {
                    found.add(resource);
                }
            }
            pending = syncer.pending(type);
        }
        awaitDurable(pending);
        found.sort((a, b) -> StoreSupport.ORDER.compare(ResourceKey.of(a), ResourceKey.of(b)));
        return found;
    }

    @Override
    public long currentRevision() {
        synchronized (lock) {
            return mustNotWait() ? revision : syncer.durableRevision();
        }
    }

    /** Records of writes that are not durable yet are left out. */
    @Override
    public AuditPage audit(AuditQuery query) {
        synchronized (lock) {
            int end = audit.size();
            while (end > 0 && !mustNotWait() && audit.get(end - 1).revision() > syncer.durableRevision()) {
                end--;
            }
            return StoreSupport.audit(audit.subList(0, end), query);
        }
    }

    @Override
    public Subscription watch(long fromRevision, Consumer<Event> listener) {
        WatchHistory.Listener registered = new WatchHistory.Listener(listener);
        synchronized (publishLock) {
            List<Event> replay;
            synchronized (lock) {
                if (fromRevision < history.compactedRevision()) {
                    throw new GoneException("revision " + fromRevision + " is compacted; oldest retained is "
                            + history.compactedRevision());
                }
                replay = history.between(fromRevision, syncer.durableRevision());
            }
            for (Event event : replay) {
                listener.accept(event);
            }
            history.register(registered);
        }
        return () -> {
            synchronized (publishLock) {
                history.remove(registered);
            }
        };
    }

    /**
     * True on a thread that reads the latest state at once: inside a commit guard, which must see every accepted write,
     * or inside a watch listener, where waiting would block the syncer that has to publish.
     */
    private boolean mustNotWait() {
        // guarding is only true while the thread that holds the lock runs a guard
        return Thread.holdsLock(lock) && guarding || Thread.holdsLock(publishLock);
    }

    /** Waits for a pending write that a read saw; throws when its fsync failed. A null ticket is already durable. */
    private void awaitDurable(GroupCommitSyncer.Ticket pending) {
        if (pending != null && !mustNotWait()) {
            pending.await();
        }
    }

    // ---- writes -----------------------------------------------------------------------------------------------------

    /** Replaces the probe that runs before each fsync; for tests. */
    void syncProbe(GroupCommitSyncer.SyncProbe probe) {
        syncer.probe(probe);
    }

    @Override
    public List<Resource> commit(List<Mutation> mutations) {
        return commit(mutations, () -> {});
    }

    @Override
    public List<Resource> commit(List<Mutation> mutations, Runnable guard) {
        GroupCommitSyncer.Ticket ticket;
        List<Resource> results;
        synchronized (lock) {
            checkUsable();
            guarding = true;
            try {
                guard.run();
            } finally {
                guarding = false;
            }
            StoreSupport.Plan plan = StoreSupport.plan(objects, mutations, revision, clock.instant());
            results = plan.results();
            if (plan.events().isEmpty()) {
                return results;
            }
            append(new LogRecord.Batch(plan.events()));
            appendAudit(plan.audit());
            for (Map.Entry<ResourceKey, Resource> change : plan.changes().entrySet()) {
                apply(change.getKey(), change.getValue());
            }
            plan.events().forEach(history::add);
            revision = plan.revision();
            ticket = enqueue(plan.events());
            scheduleSnapshotIfDue();
        }
        ticket.await();
        return results;
    }

    @Override
    public void compact(long upToRevision) {
        GroupCommitSyncer.Ticket ticket;
        synchronized (lock) {
            checkUsable();
            if (upToRevision > revision) {
                throw new IllegalArgumentException("cannot compact beyond current revision " + revision);
            }
            append(new LogRecord.Compact(upToRevision));
            history.compact(upToRevision);
            ticket = enqueue(List.of());
        }
        ticket.await();
    }

    @Override
    public String nextDayId(LocalDate day) {
        GroupCommitSyncer.Ticket ticket;
        String id;
        synchronized (lock) {
            checkUsable();
            String prefix = day.toString();
            long n = dayCounters.getOrDefault(prefix, 0L) + 1;
            append(new LogRecord.Counter(prefix, n));
            dayCounters.put(prefix, n);
            ticket = enqueue(List.of());
            id = prefix + ":" + n;
        }
        ticket.await();
        return id;
    }

    /** Sets or, for a null resource, removes one object, keeping the index in step. Caller holds {@code lock}. */
    private void apply(ResourceKey key, Resource resource) {
        Resource previous = resource == null ? objects.remove(key) : objects.put(key, resource);
        if (previous != null) {
            index.remove(previous);
        }
        if (resource != null) {
            index.add(resource);
        }
    }

    private void checkUsable() {
        if (closed) {
            throw new IllegalStateException("file store is closed");
        }
        if (syncer.failure() != null) {
            throw new UncheckedIOException(
                    "file store failed on an earlier write; restart the server", syncer.failure());
        }
    }

    /** Writes one record to the log. Caller holds {@code lock}. */
    private void append(LogRecord record) {
        try {
            eventLog.append(record.encode(), revision);
        } catch (IOException e) {
            throw syncer.fail(e);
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
            throw syncer.fail(e);
        }
        audit.addAll(records);
    }

    /** Queues a durable-wait for the record just written. Caller holds {@code lock}. */
    private GroupCommitSyncer.Ticket enqueue(List<Event> events) {
        return syncer.enqueue(revision, events, eventLog.channel());
    }

    // ---- snapshots and retention ------------------------------------------------------------------------------------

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
            SnapshotFiles.Capture capture;
            GroupCommitSyncer.Ticket barrier;
            synchronized (lock) {
                checkUsable();
                if (appendsSinceSnapshot == 0) {
                    return revision;
                }
                capture = new SnapshotFiles.Capture(
                        revision,
                        eventLog.number(),
                        history.compactedRevision(),
                        appendsSinceSnapshot,
                        new ArrayList<>(objects.values()),
                        Map.copyOf(dayCounters));
                // every line behind the capture must be durable before the file claims to cover it
                barrier = enqueue(List.of());
            }
            barrier.await();
            snapshots.write(capture);
            synchronized (lock) {
                appendsSinceSnapshot -= capture.appends();
            }
            pruneLog();
            return capture.revision();
        }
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
     * Deletes the log segments that are covered by the second-newest snapshot and outside every retention window, after
     * making the new watch floor durable. Caller holds {@code snapshotLock}.
     */
    private void pruneLog() {
        List<SnapshotFiles.SnapshotFile> found = snapshots.list();
        for (var old : found.subList(Math.min(SNAPSHOTS_KEPT, found.size()), found.size())) {
            try {
                Files.deleteIfExists(old.path());
            } catch (IOException e) {
                LOG.warn("cannot delete old snapshot {}", old.path(), e);
            }
        }
        if (found.size() < SNAPSHOTS_KEPT) {
            return;
        }
        int coverSegment;
        try {
            coverSegment = snapshots.read(found.get(SNAPSHOTS_KEPT - 1)).segment();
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
            stamps = eventLog.stamps();
            now = revision;
            current = eventLog.number();
        }
        List<Integer> victims = retention.victims(stamps, coverSegment, current, now, eventLog::path);
        if (victims.isEmpty()) {
            return;
        }
        GroupCommitSyncer.Ticket durable;
        synchronized (lock) {
            checkUsable();
            long floor = victims.stream().mapToLong(stamps::get).max().orElse(0);
            if (floor > history.compactedRevision()) {
                append(new LogRecord.Compact(floor));
                history.compact(floor);
            }
            durable = enqueue(List.of());
        }
        durable.await();
        for (int number : victims) {
            Path path = eventLog.path(number);
            if (options.archiveHook() != null) {
                options.archiveHook().accept(path);
            }
            try {
                Files.deleteIfExists(path);
                synchronized (lock) {
                    eventLog.forget(number);
                }
            } catch (IOException e) {
                LOG.warn("cannot delete log segment {}; it is kept and retried after the next snapshot", path, e);
                return;
            }
        }
        eventLog.fsyncDirectory();
    }

    // ---- lifecycle --------------------------------------------------------------------------------------------------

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
        synchronized (lock) {
            if (closed) {
                return;
            }
            closed = true;
        }
        syncer.stop();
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
            eventLog.close();
            if (fileLock != null && fileLock.isValid()) {
                fileLock.release();
            }
            if (lockChannel != null && lockChannel.isOpen()) {
                lockChannel.close();
            }
        } catch (IOException e) {
            LOG.warn("error while closing the file store in {}", dataDir, e);
        }
    }

    // ---- recovery ---------------------------------------------------------------------------------------------------

    private void recover(Path logDir) throws IOException {
        snapshots.deleteUnfinished();
        SnapshotFiles.Snapshot base = snapshots.newestValid();
        if (base == null) {
            List<Path> segments = eventLog.segments();
            if (!segments.isEmpty() && EventLog.numberOf(segments.getFirst()) != 1) {
                throw EventLog.corrupt(
                        logDir,
                        "log starts at segment " + EventLog.numberOf(segments.getFirst())
                                + " but no valid snapshot covers the earlier segments",
                        null);
            }
        } else {
            revision = base.revision();
            history.compact(base.compactedRevision());
            base.objects().forEach(this::apply);
            dayCounters.putAll(base.dayCounters());
            baseRevision = base.revision();
        }
        eventLog.recover(this::replay, () -> replayedUpTo, base == null ? 1 : base.segment());
        appendsSinceSnapshot = replayedRecords;
    }

    /**
     * Applies one replayed record. Events at or below the snapshot revision are already in the state and only restore
     * the watch history; events at or below the compacted revision are dropped from it, as they were before the restart.
     */
    private void replay(LogRecord record) {
        replayedRecords++;
        switch (record) {
            case LogRecord.Batch batch -> {
                for (Event event : batch.events()) {
                    if (event.version() > baseRevision) {
                        apply(event.key(), event.type() == EventType.DELETED ? null : event.object());
                    }
                    history.add(event);
                    revision = Math.max(revision, event.version());
                    replayedUpTo = Math.max(replayedUpTo, event.version());
                }
            }
            case LogRecord.Counter counter -> dayCounters.merge(counter.day(), counter.n(), Math::max);
            case LogRecord.Compact compact -> history.compact(compact.upTo());
        }
    }
}
