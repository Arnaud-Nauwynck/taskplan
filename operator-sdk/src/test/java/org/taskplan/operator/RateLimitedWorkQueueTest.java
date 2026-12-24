package org.taskplan.operator;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class RateLimitedWorkQueueTest {

    private RateLimitedWorkQueue<String> queue;

    @BeforeEach
    void setUp() {
        queue = new RateLimitedWorkQueue<>(new ExponentialBackoff(Duration.ofMillis(5), Duration.ofMillis(200)));
    }

    @AfterEach
    void tearDown() {
        queue.shutdown();
    }

    @Test
    void dedupsAKeyAddedWhileQueued() throws Exception {
        queue.add("a");
        queue.add("a");
        queue.add("b");
        queue.add("a");

        assertThat(queue.size()).isEqualTo(2);
        assertThat(queue.get()).isEqualTo("a");
        assertThat(queue.get()).isEqualTo("b");
    }

    @Test
    void keepsFifoOrder() throws Exception {
        queue.add("x");
        queue.add("y");
        queue.add("z");

        assertThat(queue.get()).isEqualTo("x");
        assertThat(queue.get()).isEqualTo("y");
        assertThat(queue.get()).isEqualTo("z");
    }

    @Test
    void neverHandsOutAKeyTwiceInFlight() throws Exception {
        queue.add("a");
        assertThat(queue.get()).isEqualTo("a");

        // added while in flight: not queued until done
        queue.add("a");
        assertThat(queue.size()).isZero();

        queue.done("a");
        assertThat(queue.size()).as("re-added after done").isEqualTo(1);
        assertThat(queue.get()).isEqualTo("a");
    }

    @Test
    void doneWithoutAddDoesNotRequeue() throws Exception {
        queue.add("a");
        queue.get();
        queue.done("a");

        assertThat(queue.size()).isZero();
    }

    @Test
    void getBlocksUntilAKeyArrives() throws Exception {
        CompletableFuture<String> taken = CompletableFuture.supplyAsync(() -> {
            try {
                return queue.get();
            } catch (InterruptedException e) {
                throw new IllegalStateException(e);
            }
        });

        assertThat(taken.isDone()).isFalse();
        queue.add("late");

        assertThat(taken.get(5, TimeUnit.SECONDS)).isEqualTo("late");
    }

    @Test
    void addAfterDelaysTheKey() throws Exception {
        long start = System.nanoTime();
        queue.addAfter("later", Duration.ofMillis(80));

        assertThat(queue.get()).isEqualTo("later");
        assertThat(Duration.ofNanos(System.nanoTime() - start)).isGreaterThanOrEqualTo(Duration.ofMillis(70));
    }

    @Test
    void addAfterAcceptsADelayBeyondNanosecondRange() {
        queue.addAfter("never", Duration.ofDays(365_000));

        assertThat(queue.size()).isZero();
    }

    @Test
    void addAfterWithZeroDelayQueuesNow() throws Exception {
        queue.addAfter("now", Duration.ZERO);

        assertThat(queue.size()).isEqualTo(1);
    }

    @Test
    void addRateLimitedCountsFailuresAndForgetResetsThem() throws Exception {
        queue.addRateLimited("a");
        queue.addRateLimited("a");
        assertThat(queue.numRequeues("a")).isEqualTo(2);

        queue.forget("a");
        assertThat(queue.numRequeues("a")).isZero();
    }

    @Test
    void rateLimitedRequeuesWithGrowingDelays() throws Exception {
        // base 5 ms: the first failure waits 5 ms, the second 10 ms; the pair takes at least 15 ms
        long start = System.nanoTime();
        queue.addRateLimited("a");
        assertThat(queue.get()).isEqualTo("a");
        queue.done("a");
        queue.addRateLimited("a");
        assertThat(queue.get()).isEqualTo("a");
        queue.done("a");

        assertThat(Duration.ofNanos(System.nanoTime() - start)).isGreaterThanOrEqualTo(Duration.ofMillis(14));
        assertThat(queue.numRequeues("a")).isEqualTo(2);
    }

    @Test
    void shutdownDrainsQueuedKeysThenReturnsNull() throws Exception {
        queue.add("a");
        queue.shutdown();

        assertThat(queue.isShutdown()).isTrue();
        assertThat(queue.get()).isEqualTo("a");
        assertThat(queue.get()).isNull();
    }

    @Test
    void shutdownWakesBlockedGetters() throws Exception {
        CompletableFuture<String> taken = CompletableFuture.supplyAsync(() -> {
            try {
                return queue.get();
            } catch (InterruptedException e) {
                throw new IllegalStateException(e);
            }
        });

        queue.shutdown();

        assertThat(taken.get(5, TimeUnit.SECONDS)).isNull();
    }

    @Test
    void addAfterShutdownIsIgnored() throws Exception {
        queue.shutdown();
        queue.add("a");
        queue.addAfter("b", Duration.ofMillis(5));
        queue.addRateLimited("c");
        Thread.sleep(30);

        assertThat(queue.size()).isZero();
    }

    @Test
    void rejectsNullKeys() {
        assertThatThrownBy(() -> queue.add(null)).isInstanceOf(NullPointerException.class);
    }

    @Test
    void backoffDoublesAndCaps() {
        ExponentialBackoff backoff = new ExponentialBackoff(Duration.ofMillis(5), Duration.ofSeconds(1000));

        assertThat(backoff.delay(0)).isEqualTo(Duration.ofMillis(5));
        assertThat(backoff.delay(1)).isEqualTo(Duration.ofMillis(10));
        assertThat(backoff.delay(3)).isEqualTo(Duration.ofMillis(40));
        assertThat(backoff.delay(30)).isEqualTo(Duration.ofSeconds(1000));
        assertThat(backoff.delay(500)).isEqualTo(Duration.ofSeconds(1000));
        assertThat(ExponentialBackoff.defaults().base()).isEqualTo(Duration.ofMillis(5));
    }

    @Test
    void backoffRejectsBadBounds() {
        assertThatThrownBy(() -> new ExponentialBackoff(Duration.ZERO, Duration.ofSeconds(1)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ExponentialBackoff(Duration.ofSeconds(2), Duration.ofSeconds(1)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ExponentialBackoff.defaults().delay(-1)).isInstanceOf(IllegalArgumentException.class);
    }
}
