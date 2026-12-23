package org.taskplan.server.core;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.taskplan.server.core.ApiExceptions.NotFoundException;
import org.taskplan.server.core.ApiExceptions.VersionConflictException;

/**
 * Removes expired resources (PRD-technical.md, Leases and expiry). Reads already treat an expired resource as absent; the
 * reaper deletes it so that watchers see {@code DELETED} and the store does not grow with dead leases. Each removal is one
 * {@link Mutation.Expire}, so a resource renewed in the meantime is left alone.
 *
 * <p>Time is the store's clock, injected, so tests move it explicitly. Run {@link #sweep()} directly, or {@link #start}
 * a background sweep whose delay bounds how late an expiry event can be.
 */
public final class ExpiryReaper implements AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger(ExpiryReaper.class);

    private final ResourceStore store;
    private ScheduledExecutorService scheduler; // guarded by this

    /** A reaper over {@code store}; expiry is judged by the store's clock. */
    public ExpiryReaper(ResourceStore store) {
        this.store = store;
    }

    /**
     * Removes every expired resource that is still expired and unchanged when it is reached.
     *
     * @return the number of resources removed
     */
    public int sweep() {
        int removed = 0;
        for (Resource expired : store.expired()) {
            try {
                store.commit(List.of(new Mutation.Expire(ResourceKey.of(expired), expired.version())));
                removed++;
            } catch (NotFoundException | VersionConflictException raced) {
                // renewed, deleted or re-created since the scan: not expired any more, nothing to do
            }
        }
        return removed;
    }

    /** Starts a background sweep every {@code interval}, first after one interval. Idempotent. */
    public synchronized void start(Duration interval) {
        if (scheduler != null) {
            return;
        }
        scheduler = Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread thread = new Thread(runnable, "taskplan-expiry-reaper");
            thread.setDaemon(true);
            return thread;
        });
        long millis = Math.max(1, interval.toMillis());
        scheduler.scheduleWithFixedDelay(this::sweepSafely, millis, millis, TimeUnit.MILLISECONDS);
    }

    private void sweepSafely() {
        try {
            sweep();
        } catch (RuntimeException e) {
            LOG.warn("expiry sweep failed; retrying at the next interval", e);
        }
    }

    /** Stops the background sweep, if one runs. */
    @Override
    public synchronized void close() {
        if (scheduler != null) {
            scheduler.shutdownNow();
            scheduler = null;
        }
    }
}
