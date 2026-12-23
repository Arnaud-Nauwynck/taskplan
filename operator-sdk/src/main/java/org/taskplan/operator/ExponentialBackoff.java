package org.taskplan.operator;

import java.time.Duration;

/**
 * The per-key requeue delay after failures, as in client-go's item exponential failure rate limiter: {@code base * 2^n}
 * for the n-th consecutive failure of a key, capped at {@code max}. The defaults are the PRD values: 5 ms base, 1000 s cap.
 *
 * @param base the delay after the first failure
 * @param max the cap of any delay
 */
public record ExponentialBackoff(Duration base, Duration max) {

    /** The PRD default: 5 ms, doubling, capped at 1000 s. */
    public static ExponentialBackoff defaults() {
        return new ExponentialBackoff(Duration.ofMillis(5), Duration.ofSeconds(1000));
    }

    public ExponentialBackoff {
        if (base.isNegative() || base.isZero()) {
            throw new IllegalArgumentException("base must be positive");
        }
        if (max.compareTo(base) < 0) {
            throw new IllegalArgumentException("max must not be below base");
        }
    }

    /**
     * The delay before the retry after {@code failures} previous failures of the key ({@code 0} gives {@code base}).
     *
     * @param failures the number of failures already recorded for the key, at least 0
     */
    public Duration delay(int failures) {
        if (failures < 0) {
            throw new IllegalArgumentException("failures must not be negative");
        }
        if (failures >= 31) {
            return max;
        }
        Duration delay = base.multipliedBy(1L << failures);
        return delay.compareTo(max) > 0 ? max : delay;
    }
}
