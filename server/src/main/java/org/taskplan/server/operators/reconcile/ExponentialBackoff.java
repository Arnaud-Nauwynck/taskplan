package org.taskplan.server.operators.reconcile;

import java.time.Duration;
import java.util.HashMap;
import java.util.Map;

/**
 * Per-item exponential backoff (client-go {@code ItemExponentialFailureRateLimiter}): the n-th consecutive requeue of an
 * item waits {@code base * 2^n}, capped at {@code max}. {@link #forget} resets an item after a successful reconcile.
 *
 * @param <K> the key type
 */
public final class ExponentialBackoff<K> {

    /** The base delay of the first requeue of an item: 5 ms. */
    public static final Duration BASE = Duration.ofMillis(5);

    /** The largest delay of any requeue: 1000 s. */
    public static final Duration MAX = Duration.ofSeconds(1000);

    private final Duration base;
    private final Duration max;
    private final Map<K, Integer> failures = new HashMap<>(); // guarded by this

    /** The defaults: base 5 ms, max 1000 s. */
    public ExponentialBackoff() {
        this(BASE, MAX);
    }

    public ExponentialBackoff(Duration base, Duration max) {
        if (base.isNegative() || base.isZero() || max.compareTo(base) < 0) {
            throw new IllegalArgumentException("backoff needs 0 < base <= max");
        }
        this.base = base;
        this.max = max;
    }

    /** The delay of the next requeue of {@code item}, and counts that requeue. */
    public synchronized Duration when(K item) {
        int exponent = failures.merge(item, 1, Integer::sum) - 1;
        return delayFor(exponent);
    }

    /** The number of requeues of {@code item} since it was last forgotten. */
    public synchronized int numRequeues(K item) {
        return failures.getOrDefault(item, 0);
    }

    /** Resets {@code item}: its next requeue waits the base delay again. */
    public synchronized void forget(K item) {
        failures.remove(item);
    }

    private Duration delayFor(int exponent) {
        if (exponent >= 40) {
            return max; // base * 2^40 is far above any sane maximum; avoids overflow
        }
        long nanos = base.toNanos() << exponent;
        return nanos >= max.toNanos() ? max : Duration.ofNanos(nanos);
    }
}
