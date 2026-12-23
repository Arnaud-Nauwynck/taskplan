package org.taskplan.server.admission;

import java.time.Duration;
import java.util.function.LongSupplier;

/**
 * A per-hook circuit breaker for webhook calls. After {@code threshold} consecutive failures it opens and refuses calls
 * for {@code openFor}; then one probe call is let through (half-open). A successful probe closes it, a failed one opens
 * it again. A refused call counts as a failure of the hook, so the hook's failure policy applies.
 */
final class CircuitBreaker {

    enum State {
        CLOSED,
        OPEN,
        HALF_OPEN
    }

    private final int threshold;
    private final long openNanos;
    private final LongSupplier nanoTime;

    private State state = State.CLOSED;
    private int failures;
    private long openedAt;

    /**
     * @param threshold consecutive failures that open the breaker
     * @param openFor how long it stays open before a probe is allowed
     * @param nanoTime a monotonic clock in nanoseconds
     */
    CircuitBreaker(int threshold, Duration openFor, LongSupplier nanoTime) {
        if (threshold < 1) {
            throw new IllegalArgumentException("threshold must be at least 1");
        }
        this.threshold = threshold;
        this.openNanos = openFor.toNanos();
        this.nanoTime = nanoTime;
    }

    /** True when a call may be made now; in half-open state only the single probe is admitted. */
    synchronized boolean tryAcquire() {
        switch (state) {
            case CLOSED:
                return true;
            case OPEN:
                if (nanoTime.getAsLong() - openedAt >= openNanos) {
                    state = State.HALF_OPEN;
                    return true;
                }
                return false;
            case HALF_OPEN:
            default:
                // the probe is already out; further calls wait for its outcome
                return false;
        }
    }

    synchronized void recordSuccess() {
        if (state != State.OPEN) {
            state = State.CLOSED;
            failures = 0;
        }
    }

    synchronized void recordFailure() {
        if (state == State.OPEN) {
            return;
        }
        failures++;
        if (state == State.HALF_OPEN || failures >= threshold) {
            state = State.OPEN;
            openedAt = nanoTime.getAsLong();
            failures = 0;
        }
    }

    synchronized State state() {
        return state;
    }
}
