package org.taskplan.server.store.file;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.taskplan.server.core.Event;

/**
 * The events kept for watches and the registered listeners. Two guards: the events and the compacted revision belong to
 * the store lock, the listeners to the publish lock.
 */
final class WatchHistory {

    private static final Logger LOG = LoggerFactory.getLogger(WatchHistory.class);

    /** A registered watch listener; a class of its own so that removal is by identity. */
    static final class Listener {
        private final Consumer<Event> consumer;

        Listener(Consumer<Event> consumer) {
            this.consumer = consumer;
        }

        void accept(Event event) {
            consumer.accept(event);
        }
    }

    /** In revision order. Guarded by the store lock. */
    private final List<Event> events = new ArrayList<>();

    private long compactedRevision; // guarded by the store lock
    private final List<Listener> listeners = new ArrayList<>(); // guarded by the publish lock

    /** Appends an event, unless compaction already covers it. Caller holds the store lock. */
    void add(Event event) {
        if (event.version() > compactedRevision) {
            events.add(event);
        }
    }

    /** Watches from before this revision are refused. Caller holds the store lock. */
    long compactedRevision() {
        return compactedRevision;
    }

    /** Forgets the events at or below {@code upTo}. Caller holds the store lock. */
    void compact(long upTo) {
        events.subList(0, firstAfter(upTo)).clear();
        compactedRevision = Math.max(compactedRevision, upTo);
    }

    /** A copy of the events after {@code from} up to {@code to} included. Caller holds the store lock. */
    List<Event> between(long from, long to) {
        int start = firstAfter(from);
        return List.copyOf(events.subList(start, Math.max(start, firstAfter(to))));
    }

    /** Index of the first event after {@code revision}. */
    private int firstAfter(long revision) {
        int low = 0;
        int high = events.size();
        while (low < high) {
            int mid = (low + high) >>> 1;
            if (events.get(mid).version() <= revision) {
                low = mid + 1;
            } else {
                high = mid;
            }
        }
        return low;
    }

    /** Caller holds the publish lock. */
    void register(Listener listener) {
        listeners.add(listener);
    }

    /** Caller holds the publish lock. */
    void remove(Listener listener) {
        listeners.remove(listener);
    }

    /** Delivers the event to every listener. Caller holds the publish lock. */
    void publish(Event event) {
        for (Listener listener : List.copyOf(listeners)) {
            try {
                listener.accept(event);
            } catch (RuntimeException e) {
                LOG.warn(
                        "watch listener failed on {} at revision {}; it still received the event",
                        event.key(),
                        event.version(),
                        e);
            }
        }
    }
}
