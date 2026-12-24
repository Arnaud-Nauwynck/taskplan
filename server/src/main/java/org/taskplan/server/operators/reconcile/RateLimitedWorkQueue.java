package org.taskplan.server.operators.reconcile;

import java.time.Duration;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashSet;
import java.util.PriorityQueue;
import java.util.Set;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.IntConsumer;

/**
 * A work queue of keys with the semantics of client-go's rate-limited workqueue:
 *
 * <ul>
 *   <li>dedup: a key is queued at most once, however often it is added while waiting;
 *   <li>single in-flight per key: a key handed out by {@link #get} is not handed out again until {@link #done}; an add while
 *       it is in flight is remembered and the key is queued when {@code done} is called;
 *   <li>{@link #addAfter} delays a key, and {@link #addRateLimited} delays it by its exponential backoff;
 *   <li>{@link #shutDown} stops accepting adds, drops delayed keys, and lets {@link #get} return {@code null} once the
 *       ready keys are drained.
 * </ul>
 *
 * @param <K> the key type, compared by {@code equals}
 */
public final class RateLimitedWorkQueue<K> {

    private record Delayed<K>(long readyAtNanos, long sequence, K key) {}

    /** Longer delays are cut to this, so a ready time in nanoseconds does not overflow. */
    private static final Duration MAX_DELAY = Duration.ofDays(36_500);

    private final ReentrantLock lock = new ReentrantLock();
    private final Condition changed = lock.newCondition();
    private final ExponentialBackoff<K> backoff;
    private final IntConsumer depthListener;
    private final Deque<K> ready = new ArrayDeque<>(); // queued keys, FIFO; guarded by lock
    private final Set<K> dirty = new HashSet<>(); // queued, or added while in flight; guarded by lock
    private final Set<K> processing = new HashSet<>(); // handed out by get, not yet done; guarded by lock
    private final PriorityQueue<Delayed<K>> delayed = new PriorityQueue<>((a, b) -> {
        int byTime = Long.compare(a.readyAtNanos(), b.readyAtNanos());
        return byTime != 0 ? byTime : Long.compare(a.sequence(), b.sequence());
    });
    private long sequence; // guarded by lock
    private boolean shuttingDown; // guarded by lock

    public RateLimitedWorkQueue() {
        this(new ExponentialBackoff<>(), depth -> {});
    }

    /**
     * @param backoff the per-key backoff of {@link #addRateLimited}
     * @param depthListener told the number of ready keys after each change; called outside the lock
     */
    public RateLimitedWorkQueue(ExponentialBackoff<K> backoff, IntConsumer depthListener) {
        this.backoff = backoff;
        this.depthListener = depthListener;
    }

    /** Queues {@code key} now, unless it is already queued or the queue is shut down. */
    public void add(K key) {
        int depth;
        lock.lock();
        try {
            if (shuttingDown) {
                return;
            }
            enqueue(key);
            depth = ready.size();
        } finally {
            lock.unlock();
        }
        depthListener.accept(depth);
    }

    /** Queues {@code key} after {@code delay}; a zero or negative delay queues it now. */
    public void addAfter(K key, Duration delay) {
        if (delay.isZero() || delay.isNegative()) {
            add(key);
            return;
        }
        lock.lock();
        try {
            if (shuttingDown) {
                return;
            }
            Duration capped = delay.compareTo(MAX_DELAY) > 0 ? MAX_DELAY : delay;
            long readyAt = System.nanoTime() + capped.toNanos();
            delayed.add(new Delayed<>(readyAt, sequence++, key));
            changed.signalAll();
        } finally {
            lock.unlock();
        }
    }

    /** Queues {@code key} after its backoff delay, and counts the requeue. */
    public void addRateLimited(K key) {
        addAfter(key, backoff.when(key));
    }

    /** Resets the backoff of {@code key}, after a successful reconcile. */
    public void forget(K key) {
        backoff.forget(key);
    }

    /** How many times {@code key} was requeued with backoff since it was last forgotten. */
    public int numRequeues(K key) {
        return backoff.numRequeues(key);
    }

    /**
     * Waits for the next ready key and marks it in flight. Returns {@code null} when the queue is shut down and drained.
     *
     * @throws InterruptedException when the waiting thread is interrupted
     */
    public K get() throws InterruptedException {
        int depth;
        K key;
        lock.lockInterruptibly();
        try {
            while (true) {
                promoteDelayed();
                if (!ready.isEmpty()) {
                    key = ready.pollFirst();
                    dirty.remove(key);
                    processing.add(key);
                    depth = ready.size();
                    break;
                }
                if (shuttingDown) {
                    return null;
                }
                if (delayed.isEmpty()) {
                    changed.await();
                } else {
                    long waitNanos = delayed.peek().readyAtNanos() - System.nanoTime();
                    if (waitNanos > 0) {
                        changed.awaitNanos(waitNanos);
                    }
                }
            }
        } finally {
            lock.unlock();
        }
        depthListener.accept(depth);
        return key;
    }

    /** Marks {@code key} as no longer in flight. If it was added meanwhile, it is queued now. */
    public void done(K key) {
        int depth;
        lock.lock();
        try {
            processing.remove(key);
            if (dirty.contains(key)) {
                ready.addLast(key);
                changed.signalAll();
            }
            depth = ready.size();
        } finally {
            lock.unlock();
        }
        depthListener.accept(depth);
    }

    /** Stops accepting adds and drops the delayed keys. Keys already queued are still handed out. */
    public void shutDown() {
        lock.lock();
        try {
            shuttingDown = true;
            delayed.clear();
            changed.signalAll();
        } finally {
            lock.unlock();
        }
    }

    public boolean isShuttingDown() {
        lock.lock();
        try {
            return shuttingDown;
        } finally {
            lock.unlock();
        }
    }

    /** The number of ready keys (not the delayed or in-flight ones). */
    public int length() {
        lock.lock();
        try {
            return ready.size();
        } finally {
            lock.unlock();
        }
    }

    /** The number of keys handed out and not yet done. */
    public int inFlight() {
        lock.lock();
        try {
            return processing.size();
        } finally {
            lock.unlock();
        }
    }

    /** The number of keys waiting for their delay. */
    public int delayedCount() {
        lock.lock();
        try {
            return delayed.size();
        } finally {
            lock.unlock();
        }
    }

    /** Requires the lock. A key that is in flight is only marked dirty; {@link #done} queues it. */
    private void enqueue(K key) {
        if (!dirty.add(key)) {
            return; // already queued, or already marked to be queued after its in-flight reconcile
        }
        if (processing.contains(key)) {
            return;
        }
        ready.addLast(key);
        changed.signalAll();
    }

    /** Requires the lock: moves the delayed keys whose time has come to the ready queue. */
    private void promoteDelayed() {
        long now = System.nanoTime();
        while (!delayed.isEmpty() && delayed.peek().readyAtNanos() <= now) {
            enqueue(delayed.poll().key());
        }
    }
}
