package org.taskplan.server.store.pg;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;
import java.util.function.LongConsumer;
import javax.sql.DataSource;
import org.postgresql.PGConnection;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;
import org.taskplan.server.core.ApiExceptions.GoneException;
import org.taskplan.server.core.Event;
import org.taskplan.server.core.Event.EventType;
import org.taskplan.server.core.ResourceCodec;
import org.taskplan.server.core.ResourceKey;
import org.taskplan.server.core.ResourceStore;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * The watch side of the PostgreSQL backend: reads the {@code event} table in revision order and hands each event to the
 * registered listeners. Writers are serialized by the revision row lock, so revisions become visible in order and reading
 * past the last delivered one never skips an event.
 *
 * <p>Events are delivered by whoever calls {@link #dispatch()}: the writing thread after its own commit, and a background
 * thread that {@code LISTEN}s on {@link #CHANNEL} for the commits of other server instances. A notification is only a
 * wake-up; what is delivered is always read from the table. The thread starts with the first watch and holds one
 * connection of the pool until {@link #close()}.
 *
 * <p>An instance that was not delivering for longer than the retention may find that another instance compacted events it
 * never read. Its listeners are told with their {@code onGone} callback, and delivery continues after the gap.
 */
final class PgEventTailer implements AutoCloseable {

    static final String CHANNEL = "taskplan_events";

    private static final Logger LOG = LoggerFactory.getLogger(PgEventTailer.class);
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final int BATCH = 500;
    private static final int WAIT_MILLIS = 250;
    private static final Duration RETRY_DELAY = Duration.ofSeconds(1);

    private final DataSource dataSource;
    private final JdbcClient jdbc;
    private final TransactionTemplate reads;

    /** Guards delivery: one thread at a time, so every listener sees revision order. */
    private final ReentrantLock publishLock = new ReentrantLock();

    private final List<Listener> listeners = new CopyOnWriteArrayList<>();
    private long delivered; // guarded by publishLock
    private Thread thread; // guarded by publishLock
    private volatile boolean closed;

    /** A registered watch: it gets the events after {@code from}. */
    private static final class Listener {
        final long from;
        final Consumer<Event> consumer;
        final LongConsumer onGone;

        Listener(long from, Consumer<Event> consumer, LongConsumer onGone) {
            this.from = from;
            this.consumer = consumer;
            this.onGone = onGone;
        }
    }

    /** Events read in one snapshot, with the compacted revision of that snapshot. */
    private record Batch(long compacted, List<Event> events) {}

    /**
     * @param reads a read-only repeatable-read transaction: the compacted revision and the rows are one snapshot
     */
    PgEventTailer(DataSource dataSource, JdbcClient jdbc, TransactionTemplate reads) {
        this.dataSource = dataSource;
        this.jdbc = jdbc;
        this.reads = reads;
    }

    /** See {@link ResourceStore#watch}. */
    ResourceStore.Subscription watch(long fromRevision, Consumer<Event> consumer, LongConsumer onGone) {
        publishLock.lock();
        try {
            if (closed) {
                throw new IllegalStateException("PostgreSQL store is closed");
            }
            // not from within a listener: the delivery running on this thread is still going through the events
            if (publishLock.getHoldCount() == 1) {
                drain();
            }
            Listener listener = new Listener(fromRevision, consumer, onGone);
            long after = fromRevision;
            while (true) {
                List<Event> replay = readAfter(after, delivered, fromRevision).events();
                if (replay.isEmpty()) {
                    break;
                }
                replay.forEach(event -> publish(listener, event));
                after = replay.getLast().version();
            }
            listeners.add(listener);
            startThread();
            return () -> listeners.remove(listener);
        } finally {
            publishLock.unlock();
        }
    }

    /**
     * Delivers every committed event not yet delivered. A call from within a listener returns at once: the delivery
     * running on this thread picks up the new events after the current one.
     */
    void dispatch() {
        if (publishLock.isHeldByCurrentThread()) {
            return;
        }
        publishLock.lock();
        try {
            drain();
        } finally {
            publishLock.unlock();
        }
    }

    /** The delivery loop of {@link #dispatch()}. Caller holds {@code publishLock}. */
    private void drain() {
        if (listeners.isEmpty()) {
            delivered = currentRevision();
            return;
        }
        while (true) {
            Batch batch = readAfter(delivered, Long.MAX_VALUE, null);
            if (batch.compacted() > delivered) {
                skipCompacted(batch.compacted());
            }
            if (batch.events().isEmpty()) {
                return;
            }
            for (Event event : batch.events()) {
                delivered = event.version();
                for (Listener listener : listeners) {
                    if (event.version() > listener.from) {
                        publish(listener, event);
                    }
                }
            }
        }
    }

    /** Moves past events that were compacted before delivery, and tells the listeners that needed them. */
    private void skipCompacted(long compacted) {
        LOG.warn("events in ({}, {}] were compacted before this instance delivered them", delivered, compacted);
        delivered = compacted;
        for (Listener listener : listeners) {
            if (compacted > listener.from) {
                try {
                    listener.onGone.accept(compacted);
                } catch (RuntimeException e) {
                    LOG.warn("watch listener failed to handle the events lost up to revision {}", compacted, e);
                }
            }
        }
    }

    /**
     * The next events in ({@code after}, {@code upTo}].
     *
     * @param resumeFrom when not null, the revision a new watch resumes from
     * @throws GoneException when {@code resumeFrom} is older than the compacted revision, checked in the same snapshot as
     *     the read
     */
    private Batch readAfter(long after, long upTo, Long resumeFrom) {
        return reads.execute(status -> {
            long compacted = jdbc.sql("SELECT compacted FROM revision WHERE id = 1")
                    .query(Long.class)
                    .single();
            if (resumeFrom != null && resumeFrom < compacted) {
                throw new GoneException("revision " + resumeFrom + " is compacted; oldest retained is " + compacted);
            }
            List<Event> events = jdbc.sql(
                            "SELECT revision, type, plan, id, event_type, object, previous_labels, previous_fields"
                                    + " FROM event WHERE revision > :after AND revision <= :upTo ORDER BY revision LIMIT :limit")
                    .param("after", after)
                    .param("upTo", upTo)
                    .param("limit", BATCH)
                    .query(PgEventTailer::toEvent)
                    .list();
            return new Batch(compacted, events);
        });
    }

    private long currentRevision() {
        return jdbc.sql("SELECT value FROM revision WHERE id = 1")
                .query(Long.class)
                .single();
    }

    private static Event toEvent(ResultSet rs, int rowNum) throws SQLException {
        String previous = rs.getString("previous_labels");
        String previousFields = rs.getString("previous_fields");
        return new Event(
                EventType.valueOf(rs.getString("event_type")),
                new ResourceKey(rs.getString("type"), rs.getString("plan"), rs.getString("id")),
                rs.getLong("revision"),
                ResourceCodec.fromJson(rs.getString("object").getBytes(StandardCharsets.UTF_8)),
                previous == null ? null : ResourceCodec.parseLabels(json(previous)),
                previousFields == null ? null : (ObjectNode) json(previousFields));
    }

    private static JsonNode json(String text) {
        return JSON.readTree(text);
    }

    private static void publish(Listener listener, Event event) {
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

    private void startThread() {
        if (thread == null) {
            thread = new Thread(this::listenLoop, "taskplan-pg-events");
            thread.setDaemon(true);
            thread.start();
        }
    }

    /** Listens until closed, reconnecting after a failure. Every (re)connect catches up on the table. */
    private void listenLoop() {
        while (!closed) {
            try (Connection connection = dataSource.getConnection()) {
                connection.setAutoCommit(true);
                try (Statement statement = connection.createStatement()) {
                    statement.execute("LISTEN " + CHANNEL);
                    try {
                        PGConnection pg = connection.unwrap(PGConnection.class);
                        dispatch();
                        while (!closed) {
                            var notifications = pg.getNotifications(WAIT_MILLIS);
                            if (notifications != null && notifications.length > 0) {
                                dispatch();
                            }
                        }
                    } finally {
                        // the connection goes back to the pool: it must not keep collecting notifications
                        statement.execute("UNLISTEN *");
                    }
                }
            } catch (SQLException | RuntimeException e) {
                if (!closed) {
                    LOG.warn("PostgreSQL event listener failed; reconnecting", e);
                    pause();
                }
            }
        }
    }

    private void pause() {
        try {
            Thread.sleep(RETRY_DELAY);
        } catch (InterruptedException e) {
            closed = true;
        }
    }

    /** Stops the background thread and drops the listeners. Calling it twice is harmless. */
    @Override
    public void close() {
        Thread running;
        publishLock.lock();
        try {
            closed = true;
            listeners.clear();
            running = thread;
        } finally {
            publishLock.unlock();
        }
        if (running != null) {
            try {
                running.join();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }
}
