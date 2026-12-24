package org.taskplan.operator;

import java.time.Duration;
import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/**
 * A work queue of keys with the client-go workqueue semantics the operators rely on (PRD-technical.md, Built-in operators):
 *
 * <ul>
 *   <li><b>Dedup</b>: a key added while it is queued is queued once.
 *   <li><b>Single in-flight per key</b>: a key handed out by {@link #get} is not handed out again until {@link #done}; a key
 *       added meanwhile is queued again by {@code done}, so no change is lost and no two workers reconcile one key.
 *   <li><b>Rate-limited requeue</b>: {@link #addRateLimited} re-adds the key after the delay of an {@link ExponentialBackoff}
 *       for its consecutive failures; {@link #forget} resets them.
 *   <li><b>Delayed requeue</b>: {@link #addAfter} adds the key after a fixed delay.
 * </ul>
 *
 * <p>Thread-safe. {@link #get} blocks until a key is available or the queue is shut down.
 *
 * @param <K> the key type; equal keys are the same work item
 */
public final class RateLimitedWorkQueue<K> implements AutoCloseable {

    private final Object lock = new Object();
    private final ExponentialBackoff backoff;
    private final ArrayDeque<K> ready = new ArrayDeque<>(); // queued, FIFO; guarded by lock
    private final Set<K> dirty = new HashSet<>(); // added and not yet handed out; guarded by lock
    private final Set<K> processing = new HashSet<>(); // handed out, not yet done; guarded by lock
    private final Map<K, Integer> failures = new HashMap<>(); // guarded by lock
    private final Map<K, ScheduledFuture<?>> delayed = new HashMap<>(); // pending timers; guarded by lock
    private final ScheduledExecutorService timer;
    private boolean shutdown; // guarded by lock

    /** A queue with the default backoff. */
    public RateLimitedWorkQueue() {
        this(ExponentialBackoff.defaults());
    }

    /** @param backoff the delays of {@link #addRateLimited} */
    public RateLimitedWorkQueue(ExponentialBackoff backoff) {
        this.backoff = Objects.requireNonNull(backoff, "backoff");
        this.timer = Executors.newSingleThreadScheduledExecutor(
                Thread.ofVirtual().name("workqueue-timer").factory());
    }

    /** Queues {@code key}, unless it is already queued (it is then handed out once more after {@link #done} if needed). */
    public void add(K key) {
        Objects.requireNonNull(key, "key");
        synchronized (lock) {
            if (shutdown || !dirty.add(key)) {
                return;
            }
            if (!processing.contains(key)) {
                ready.addLast(key);
                lock.notifyAll();
            }
        }
    }

    /** Queues {@code key} after {@code delay}; a zero or negative delay queues it now. */
    public void addAfter(K key, Duration delay) {
        Objects.requireNonNull(key, "key");
        if (delay.isZero() || delay.isNegative()) {
            add(key);
            return;
        }
        synchronized (lock) {
            if (shutdown) {
                return;
            }
            ScheduledFuture<?> previous = delayed.remove(key);
            if (previous != null) {
                previous.cancel(false);
            }
            ScheduledFuture<?> future = timer.schedule(
                    () -> {
                        synchronized (lock) {
                            delayed.remove(key);
                        }
                        add(key);
                    },
                    TimeUnit.NANOSECONDS.convert(delay), // saturates where delay.toNanos() overflows
                    TimeUnit.NANOSECONDS);
            delayed.put(key, future);
        }
    }

    /**
     * Queues {@code key} after the backoff delay of its consecutive failures, and counts one more failure. The first call
     * for a key waits the base delay.
     */
    public void addRateLimited(K key) {
        Duration delay;
        synchronized (lock) {
            int count = failures.merge(key, 1, Integer::sum);
            delay = backoff.delay(count - 1);
        }
        addAfter(key, delay);
    }

    /** The number of consecutive {@link #addRateLimited} calls for {@code key} since its last {@link #forget}. */
    public int numRequeues(K key) {
        synchronized (lock) {
            return failures.getOrDefault(key, 0);
        }
    }

    /** Resets the failure count of {@code key}: its next {@link #addRateLimited} waits the base delay again. */
    public void forget(K key) {
        synchronized (lock) {
            failures.remove(key);
        }
    }

    /**
     * Hands out the next queued key, waiting for one. The key is in flight until {@link #done}. Returns null once the queue
     * is shut down and empty.
     *
     * @throws InterruptedException when the waiting thread is interrupted
     */
    public K get() throws InterruptedException {
        synchronized (lock) {
            while (ready.isEmpty() && !shutdown) {
                lock.wait();
            }
            if (ready.isEmpty()) {
                return null;
            }
            K key = ready.removeFirst();
            dirty.remove(key);
            processing.add(key);
            return key;
        }
    }

    /** Ends the in-flight work on {@code key}; a key added meanwhile is queued again. */
    public void done(K key) {
        synchronized (lock) {
            processing.remove(key);
            if (dirty.contains(key) && !shutdown) {
                ready.addLast(key);
                lock.notifyAll();
            }
        }
    }

    /** The number of keys waiting to be handed out (not the ones in flight, nor the delayed ones). */
    public int size() {
        synchronized (lock) {
            return ready.size();
        }
    }

    /** Whether {@link #shutdown} was called. */
    public boolean isShutdown() {
        synchronized (lock) {
            return shutdown;
        }
    }

    /**
     * Stops the queue: pending delayed keys are dropped, {@link #add} becomes a no-op, and {@link #get} returns null once
     * the queued keys are drained. Keys in flight still end with {@link #done}. Calling it again is harmless.
     */
    public void shutdown() {
        synchronized (lock) {
            if (shutdown) {
                return;
            }
            shutdown = true;
            for (ScheduledFuture<?> future : delayed.values()) {
                future.cancel(false);
            }
            delayed.clear();
            lock.notifyAll();
        }
        timer.shutdownNow();
    }

    /** Same as {@link #shutdown}. */
    @Override
    public void close() {
        shutdown();
    }
}
