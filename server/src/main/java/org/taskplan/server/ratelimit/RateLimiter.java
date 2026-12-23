package org.taskplan.server.ratelimit;

import java.time.Clock;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Token buckets keyed by string (PRD.md, API rate limits). Each key has its own bucket, created full on first use. A bucket
 * refills at {@code perSecond} tokens and holds at most {@code burst}; a request takes one token or is refused with the time
 * until the next token.
 *
 * <p>The buckets are kept in memory, so limits restart with the server. They are not shared between replicas.
 */
public final class RateLimiter {

    /**
     * The outcome of one {@link #tryAcquire} call.
     *
     * @param allowed true when a token was taken
     * @param retryAfter when refused, the time until a token is available (at least one second); null when allowed
     */
    public record Decision(boolean allowed, Duration retryAfter) {

        static final Decision ALLOWED = new Decision(true, null);
    }

    private final Clock clock;
    private final Map<String, Bucket> buckets = new ConcurrentHashMap<>();

    public RateLimiter(Clock clock) {
        this.clock = clock;
    }

    /**
     * Takes one token from the bucket of {@code key}, creating the bucket with {@code perSecond} and {@code burst} on first use.
     * The rate of an existing bucket is kept as created.
     */
    public Decision tryAcquire(String key, double perSecond, int burst) {
        if (perSecond <= 0 || burst < 1) {
            throw new IllegalArgumentException("rate must be positive and burst at least 1");
        }
        Bucket bucket = buckets.computeIfAbsent(key, k -> new Bucket(perSecond, burst, clock.millis()));
        return bucket.tryAcquire(clock.millis());
    }

    /** Number of keys with a bucket. */
    public int size() {
        return buckets.size();
    }

    private static final class Bucket {
        private final double perSecond;
        private final double burst;
        private double tokens;
        private long lastMillis;

        Bucket(double perSecond, int burst, long nowMillis) {
            this.perSecond = perSecond;
            this.burst = burst;
            this.tokens = burst;
            this.lastMillis = nowMillis;
        }

        synchronized Decision tryAcquire(long nowMillis) {
            long elapsed = Math.max(0, nowMillis - lastMillis);
            tokens = Math.min(burst, tokens + elapsed * perSecond / 1000.0);
            lastMillis = nowMillis;
            if (tokens >= 1.0) {
                tokens -= 1.0;
                return Decision.ALLOWED;
            }
            double waitSeconds = (1.0 - tokens) / perSecond;
            long wholeSeconds = Math.max(1, (long) Math.ceil(waitSeconds));
            return new Decision(false, Duration.ofSeconds(wholeSeconds));
        }
    }
}
