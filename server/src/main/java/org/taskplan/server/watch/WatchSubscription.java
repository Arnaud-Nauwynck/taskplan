package org.taskplan.server.watch;

import java.time.Duration;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import org.taskplan.server.core.Event;

/**
 * One watch: a bounded queue of matching items filled by the {@link WatchHub} and drained by the caller. A subscriber
 * that falls behind by more than its queue closes on its own; other subscribers are not affected.
 */
public final class WatchSubscription implements AutoCloseable {

    private final WatchHub hub;
    private final WatchFilter filter;
    private final BlockingQueue<WatchItem> queue; // linked, so an idle watch does not pay for its capacity
    private final long since;
    private boolean closed; // guarded by hub's lock
    private String closeReason; // guarded by hub's lock
    private volatile long delivered; // revision of the last item returned to the caller

    WatchSubscription(WatchHub hub, WatchFilter filter, int capacity, long resumeFrom) {
        this.hub = hub;
        this.filter = filter;
        this.queue = new LinkedBlockingQueue<>(Math.max(1, capacity));
        this.since = resumeFrom;
        this.delivered = resumeFrom;
    }

    /** The filter this watch applies. */
    public WatchFilter filter() {
        return filter;
    }

    /**
     * The next item, waiting up to {@code idle} for one. When nothing arrives in that time a bookmark carrying the
     * current revision is returned, so an idle watch can resume without relisting.
     *
     * @throws InterruptedException when the waiting thread is interrupted
     */
    public WatchItem next(Duration idle) throws InterruptedException {
        synchronized (hub.lock()) {
            if (closed) {
                return closedItem();
            }
        }
        WatchItem item = queue.poll(idle.toNanos(), TimeUnit.NANOSECONDS);
        if (item == null) {
            synchronized (hub.lock()) {
                if (closed) {
                    return closedItem();
                }
                item = queue.poll();
                if (item == null) {
                    item = new WatchItem.Bookmark(Math.max(hub.latestLocked(), delivered));
                }
            }
        }
        if (item instanceof WatchItem.Closed) {
            synchronized (hub.lock()) {
                return closedItem();
            }
        }
        delivered = revisionOf(item);
        return item;
    }

    /** Ends the watch. Items already queued are dropped; a later {@link #next} returns {@link WatchItem.Closed}. */
    @Override
    public void close() {
        hub.unsubscribe(this);
    }

    /** Whether the watch has been closed, by the caller or by an overflow. */
    public boolean isClosed() {
        synchronized (hub.lock()) {
            return closed;
        }
    }

    /** Queues an item during replay or live fan-out. The hub holds its lock. False when the queue is full. */
    boolean offer(WatchItem item) {
        return queue.offer(item);
    }

    /** Queues an item during a subscription's initial backlog; the queue was sized to hold it. */
    void offerInitial(WatchItem item) {
        queue.add(item);
    }

    /** Whether the watch started before {@code revision}, so it expects the events up to it. For the hub. */
    boolean resumesBefore(long revision) {
        return since < revision;
    }

    /** Ends the watch after an overflow. The hub holds its lock. */
    void overflow() {
        closeLocked("slow consumer: buffer overflowed; resume from revision " + delivered);
    }

    /** Ends the watch with {@code reason}. The hub holds its lock. */
    void closeLocked(String reason) {
        if (!closed) {
            closed = true;
            closeReason = reason;
            queue.clear();
            queue.add(new WatchItem.Closed(reason, delivered)); // wakes a reader waiting in next()
        }
    }

    private WatchItem closedItem() {
        return new WatchItem.Closed(closeReason == null ? "watch closed" : closeReason, delivered);
    }

    private static long revisionOf(WatchItem item) {
        return switch (item) {
            case WatchItem.Change change -> change.event().version();
            case WatchItem.Bookmark bookmark -> bookmark.revision();
            case WatchItem.Closed closed -> closed.resumeFrom();
        };
    }

    /**
     * The event this watch delivers for {@code event} (see {@link WatchFilter#deliver}), or null when it is not after the
     * resume point or does not pass the filter. For the hub.
     */
    Event deliverable(Event event) {
        return event.version() > since ? filter.deliver(event) : null;
    }
}
