package org.taskplan.server.watch;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import org.taskplan.server.core.ApiExceptions.GoneException;
import org.taskplan.server.core.Event;
import org.taskplan.server.core.ResourceStore;

/**
 * The watch engine (PRD-technical.md, Watch implementation). One subscription on the store feeds a ring buffer of the
 * most recent events, and every watch is a filter over that stream.
 *
 * <ul>
 *   <li>Order: events reach each watch in global revision order, each at most once.
 *   <li>Resume: a watch from a revision still in the buffer is served from memory; an older one replays the store's
 *       event log for the missing part. A revision older than the store's retention is {@link GoneException} (410).
 *   <li>Slow consumers: each watch has a bounded queue. When it overflows, only that watch is closed; the client
 *       resumes from the last revision it received.
 *   <li>Lost events: when the store compacted events before delivering them to this instance, the buffer is dropped and
 *       every watch that needed them is closed; resuming it is then {@link GoneException}, so the client lists again.
 *   <li>Bookmarks: an idle watch receives a bookmark carrying the current revision (see {@link WatchSubscription#next}).
 * </ul>
 *
 * <p>Lock order: the hub's lock is never held while calling the store (the store calls the hub's listener while it
 * holds its own lock).
 */
public final class WatchHub implements AutoCloseable {

    /** Events kept in memory for resumes. */
    public static final int DEFAULT_RING_CAPACITY = 10_000;

    /** Items a watch may queue before it is closed as a slow consumer. */
    public static final int DEFAULT_QUEUE_CAPACITY = 1_024;

    private static final String SHUTDOWN = "server is shutting down";

    private final ResourceStore store;
    private final int ringCapacity;
    private final Object lock = new Object();
    private final ArrayDeque<Event> ring = new ArrayDeque<>();
    private final Set<WatchSubscription> subscribers = new LinkedHashSet<>();
    private final ResourceStore.Subscription storeSubscription;
    private long latest; // revision of the last event seen, guarded by lock
    private boolean closed; // guarded by lock
    private long bufferedFrom; // revision of the oldest buffered event; latest + 1 when the buffer is empty

    /**
     * Starts following the store from its current revision.
     *
     * @param ringCapacity how many recent events resumes are served from memory for
     */
    public WatchHub(ResourceStore store, int ringCapacity) {
        if (ringCapacity < 1) {
            throw new IllegalArgumentException("ringCapacity must be positive");
        }
        this.store = store;
        this.ringCapacity = ringCapacity;
        long current = store.currentRevision();
        this.latest = current;
        this.bufferedFrom = current + 1;
        this.storeSubscription = store.watch(current, this::onEvent, this::onGone);
    }

    /**
     * Opens a watch that delivers the events matching {@code filter} with a revision after {@code sinceRevision}, then
     * every later matching event. On a closed hub the returned watch is already closed.
     *
     * @param sinceRevision the revision the caller has already seen; 0 for everything the store retains
     * @param queueCapacity how many items the watch may queue before it is closed as a slow consumer
     * @throws GoneException when {@code sinceRevision} is older than the store's retained history
     */
    public WatchSubscription subscribe(long sinceRevision, WatchFilter filter, int queueCapacity) {
        while (true) {
            long from;
            synchronized (lock) {
                if (closed) {
                    WatchSubscription ended = new WatchSubscription(this, filter, 1, sinceRevision);
                    ended.closeLocked(SHUTDOWN);
                    return ended;
                }
                from = bufferedFrom;
            }
            List<Event> history = sinceRevision + 1 >= from ? List.of() : replay(sinceRevision, from);
            synchronized (lock) {
                if (closed || bufferedFrom > from) {
                    // closed meanwhile, or the buffer moved past the point the history was read up to: start over
                    continue;
                }
                List<WatchItem> backlog = new ArrayList<>();
                for (Event event : history) {
                    Event delivered = filter.deliver(event);
                    if (delivered != null) {
                        backlog.add(new WatchItem.Change(delivered));
                    }
                }
                for (Event event : ring) {
                    if (event.version() > sinceRevision) {
                        Event delivered = filter.deliver(event);
                        if (delivered != null) {
                            backlog.add(new WatchItem.Change(delivered));
                        }
                    }
                }
                WatchSubscription subscription =
                        new WatchSubscription(this, filter, queueCapacity + backlog.size(), sinceRevision);
                backlog.forEach(subscription::offerInitial);
                subscribers.add(subscription);
                return subscription;
            }
        }
    }

    /**
     * Checks that a watch could resume from {@code revision}.
     *
     * @throws GoneException when the events after it are no longer retained
     */
    public void requireResumable(long revision) {
        long from;
        synchronized (lock) {
            from = bufferedFrom;
        }
        if (revision + 1 < from) {
            replay(revision, from);
        }
    }

    /** Revision of the last committed write of the store: no watch can resume from beyond it. */
    public long storeRevision() {
        return store.currentRevision();
    }

    /** Revision of the last event the hub has seen: where a watch for new events only starts. */
    public long latestRevision() {
        synchronized (lock) {
            return latest;
        }
    }

    /** The events of the store's log in ({@code since}, {@code before}). */
    private List<Event> replay(long since, long before) {
        List<Event> out = new ArrayList<>();
        ResourceStore.Subscription replay = store.watch(since, event -> {
            if (event.version() < before) {
                out.add(event);
            }
        });
        replay.close();
        return out;
    }

    /** Revision of the last event the hub has seen. Caller holds the lock. */
    long latestLocked() {
        return latest;
    }

    Object lock() {
        return lock;
    }

    /** Removes a watch. */
    void unsubscribe(WatchSubscription subscription) {
        synchronized (lock) {
            subscribers.remove(subscription);
            subscription.closeLocked("watch closed by the caller");
        }
    }

    /** Stops following the store and closes every watch. Calling it twice is harmless. */
    @Override
    public void close() {
        storeSubscription.close();
        synchronized (lock) {
            closed = true;
            for (WatchSubscription subscription : subscribers) {
                subscription.closeLocked(SHUTDOWN);
            }
            subscribers.clear();
        }
    }

    /** Number of open watches, for diagnostics and tests. */
    public int subscriberCount() {
        synchronized (lock) {
            return subscribers.size();
        }
    }

    /** The store lost the events up to {@code compacted} before delivering them (see {@link ResourceStore#watch}). */
    void onGone(long compacted) {
        synchronized (lock) {
            ring.clear();
            latest = compacted;
            bufferedFrom = compacted + 1;
            Iterator<WatchSubscription> iterator = subscribers.iterator();
            while (iterator.hasNext()) {
                WatchSubscription subscription = iterator.next();
                if (subscription.resumesBefore(compacted)) {
                    subscription.closeLocked(
                            "events up to revision " + compacted + " were compacted before delivery; list again");
                    iterator.remove();
                }
            }
        }
    }

    private void onEvent(Event event) {
        synchronized (lock) {
            ring.addLast(event);
            latest = event.version();
            while (ring.size() > ringCapacity) {
                ring.removeFirst();
            }
            bufferedFrom = ring.peekFirst().version();
            Iterator<WatchSubscription> iterator = subscribers.iterator();
            while (iterator.hasNext()) {
                WatchSubscription subscription = iterator.next();
                Event delivered = subscription.deliverable(event);
                if (delivered == null) {
                    continue;
                }
                if (!subscription.offer(new WatchItem.Change(delivered))) {
                    subscription.overflow();
                    iterator.remove();
                }
            }
        }
    }
}
