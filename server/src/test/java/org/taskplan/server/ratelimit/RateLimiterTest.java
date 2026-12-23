package org.taskplan.server.ratelimit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import org.junit.jupiter.api.Test;

class RateLimiterTest {

    /** A clock the test moves by hand. */
    static final class ManualClock extends Clock {
        private Instant now = Instant.parse("2026-01-01T00:00:00Z");

        void advance(Duration by) {
            now = now.plus(by);
        }

        @Override
        public ZoneOffset getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(java.time.ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }

    @Test
    void burstIsAllowedThenRefusedWithTheWaitForNextToken() {
        ManualClock clock = new ManualClock();
        RateLimiter limiter = new RateLimiter(clock);

        for (int i = 0; i < 3; i++) {
            assertThat(limiter.tryAcquire("p", 1.0, 3).allowed()).isTrue();
        }
        RateLimiter.Decision refused = limiter.tryAcquire("p", 1.0, 3);
        assertThat(refused.allowed()).isFalse();
        // One token every second: the next one is due in a whole second.
        assertThat(refused.retryAfter()).isEqualTo(Duration.ofSeconds(1));
    }

    @Test
    void bucketRefillsWithTimeAndNeverExceedsBurst() {
        ManualClock clock = new ManualClock();
        RateLimiter limiter = new RateLimiter(clock);
        for (int i = 0; i < 2; i++) {
            limiter.tryAcquire("p", 2.0, 2);
        }
        assertThat(limiter.tryAcquire("p", 2.0, 2).allowed()).isFalse();

        clock.advance(Duration.ofMillis(500)); // 2 tokens per second: one token back
        assertThat(limiter.tryAcquire("p", 2.0, 2).allowed()).isTrue();
        assertThat(limiter.tryAcquire("p", 2.0, 2).allowed()).isFalse();

        clock.advance(Duration.ofHours(1)); // long quiet period: capped at the burst of 2
        assertThat(limiter.tryAcquire("p", 2.0, 2).allowed()).isTrue();
        assertThat(limiter.tryAcquire("p", 2.0, 2).allowed()).isTrue();
        assertThat(limiter.tryAcquire("p", 2.0, 2).allowed()).isFalse();
    }

    @Test
    void keysHaveSeparateBuckets() {
        RateLimiter limiter = new RateLimiter(new ManualClock());
        assertThat(limiter.tryAcquire("a", 1.0, 1).allowed()).isTrue();
        assertThat(limiter.tryAcquire("a", 1.0, 1).allowed()).isFalse();
        assertThat(limiter.tryAcquire("b", 1.0, 1).allowed()).isTrue();
        assertThat(limiter.size()).isEqualTo(2);
    }

    @Test
    void slowRateReportsTheWholeSecondsUntilTheNextToken() {
        ManualClock clock = new ManualClock();
        RateLimiter limiter = new RateLimiter(clock);
        limiter.tryAcquire("p", 0.1, 1); // one token every ten seconds
        RateLimiter.Decision refused = limiter.tryAcquire("p", 0.1, 1);
        assertThat(refused.retryAfter()).isEqualTo(Duration.ofSeconds(10));
    }

    @Test
    void invalidRateIsRejected() {
        RateLimiter limiter = new RateLimiter(new ManualClock());
        assertThatThrownBy(() -> limiter.tryAcquire("p", 0, 1)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> limiter.tryAcquire("p", 1.0, 0)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void watchBudgetLimitsOpenStreamsPerPrincipalAndReleasesSlots() {
        WatchBudget budget = new WatchBudget(2);
        assertThat(budget.tryAcquire("user:a")).isTrue();
        assertThat(budget.tryAcquire("user:a")).isTrue();
        assertThat(budget.tryAcquire("user:a")).isFalse();
        assertThat(budget.tryAcquire("user:b")).isTrue(); // another principal has its own budget

        budget.release("user:a");
        assertThat(budget.openCount("user:a")).isEqualTo(1);
        assertThat(budget.tryAcquire("user:a")).isTrue();

        budget.release("user:a");
        budget.release("user:a");
        budget.release("user:a"); // releasing more than held is harmless
        assertThat(budget.openCount("user:a")).isZero();
    }
}
