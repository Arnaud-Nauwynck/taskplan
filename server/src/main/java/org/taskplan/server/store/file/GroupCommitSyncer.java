package org.taskplan.server.store.file;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.channels.ClosedChannelException;
import java.nio.channels.FileChannel;
import java.util.ArrayDeque;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.function.Consumer;
import org.taskplan.server.core.Event;
import org.taskplan.server.core.ResourceKey;

/**
 * Group commit. One thread forces the log once for all lines written since its last pass, publishes their events in
 * revision order under {@code publishLock}, then releases the callers. It also tracks which resources have a write that
 * is not durable yet, and whether the store failed.
 *
 * <p>Methods that say "caller holds lock" mean the store lock given to the constructor. The syncer thread takes
 * {@code publishLock} and {@code lock} one after the other, never {@code publishLock} inside {@code lock}.
 */
final class GroupCommitSyncer {

    /** Runs before the segments are forced; tests replace it to delay or fail an fsync. */
    interface SyncProbe {
        void beforeForce() throws IOException;
    }

    /** A written but not yet durable record. */
    static final class Ticket {
        private final long revision;
        private final List<Event> events;
        private final FileChannel channel;
        private final CompletableFuture<Void> durable = new CompletableFuture<>();

        private Ticket(long revision, List<Event> events, FileChannel channel) {
            this.revision = revision;
            this.events = events;
            this.channel = channel;
        }

        /** The store revision once this record is durable. */
        long revision() {
            return revision;
        }

        /** Returns once the record is durable and published; throws when its fsync failed. */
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

    private final Object lock;
    private final Object publishLock;
    private final Consumer<Event> publisher;
    private final ArrayDeque<Ticket> queue = new ArrayDeque<>(); // guarded by lock
    /** The last write not yet durable of a key, and of a type. Guarded by {@code lock}. */
    private final Map<ResourceKey, Ticket> pendingKeys = new HashMap<>();

    private final Map<String, Ticket> pendingTypes = new HashMap<>();
    private final Thread thread = new Thread(this::run, "taskplan-log-sync");
    private IOException failure; // guarded by lock
    private boolean stopping; // guarded by lock
    private volatile long durableRevision; // written under publishLock once started
    private volatile SyncProbe probe = () -> {};

    GroupCommitSyncer(Object lock, Object publishLock, Consumer<Event> publisher) {
        this.lock = lock;
        this.publishLock = publishLock;
        this.publisher = publisher;
        thread.setDaemon(true);
    }

    void start(long recoveredRevision) {
        durableRevision = recoveredRevision;
        thread.start();
    }

    /** Lets the thread make every queued record durable, then end. The caller must not hold {@code lock}. */
    void stop() {
        synchronized (lock) {
            stopping = true;
            lock.notifyAll();
        }
        boolean interrupted = false;
        while (thread.isAlive()) {
            try {
                thread.join();
            } catch (InterruptedException e) {
                interrupted = true;
            }
        }
        if (interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    void probe(SyncProbe replacement) {
        this.probe = replacement;
    }

    /** The highest revision that is durable and published. */
    long durableRevision() {
        return durableRevision;
    }

    /** Queues the record just written to {@code channel}. Caller holds {@code lock}. */
    Ticket enqueue(long revision, List<Event> events, FileChannel channel) {
        Ticket ticket = new Ticket(revision, events, channel);
        for (Event event : events) {
            pendingKeys.put(event.key(), ticket);
            pendingTypes.put(event.key().type(), ticket);
        }
        queue.add(ticket);
        lock.notifyAll();
        return ticket;
    }

    /** The pending write of the key, or null. Caller holds {@code lock}. */
    Ticket pending(ResourceKey key) {
        return pendingKeys.get(key);
    }

    /** The last pending write of the type, or null. Caller holds {@code lock}. */
    Ticket pending(String type) {
        return pendingTypes.get(type);
    }

    /** The last pending write of any type, or null. Caller holds {@code lock}. */
    Ticket latestPending() {
        return pendingTypes.values().stream()
                .max(Comparator.comparingLong(Ticket::revision))
                .orElse(null);
    }

    /** The first write or fsync failure, or null. Caller holds {@code lock}. */
    IOException failure() {
        return failure;
    }

    /** Records a failure, after which the store refuses writes. Caller holds {@code lock}. */
    UncheckedIOException fail(IOException e) {
        if (failure == null) {
            failure = e;
        }
        return new UncheckedIOException("log write failed; restart the server", e);
    }

    private void run() {
        while (true) {
            List<Ticket> batch;
            IOException error;
            synchronized (lock) {
                while (queue.isEmpty() && !stopping) {
                    try {
                        lock.wait();
                    } catch (InterruptedException ignored) {
                        // the syncer only ends through stop()
                    }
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
                // the pending entries stay: reads of these writes keep failing
                UncheckedIOException cause;
                synchronized (lock) {
                    cause = fail(error);
                }
                batch.forEach(t -> t.durable.completeExceptionally(cause));
                continue;
            }
            synchronized (publishLock) {
                for (Ticket ticket : batch) {
                    ticket.events.forEach(publisher);
                    durableRevision = Math.max(durableRevision, ticket.revision);
                }
            }
            synchronized (lock) {
                for (Ticket ticket : batch) {
                    for (Event event : ticket.events) {
                        pendingKeys.remove(event.key(), ticket);
                        pendingTypes.remove(event.key().type(), ticket);
                    }
                }
            }
            batch.forEach(t -> t.durable.complete(null));
        }
    }

    /**
     * Forces each distinct segment of the batch. A segment closed by rotation was forced just before it closed, so a
     * closed channel counts as durable.
     */
    private IOException forceAll(List<Ticket> batch) {
        try {
            probe.beforeForce();
        } catch (IOException e) {
            return e;
        }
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
}
