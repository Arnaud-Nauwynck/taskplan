package org.taskplan.server.operators.reconcile;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/** The work queue on its own: dedup, single in-flight per key, backoff and delays, and shutdown. */
class RateLimitedWorkQueueTest {

    private static final Duration LONG = Duration.ofSeconds(30);

    @Test
    void dedupsKeysWhileQueued() throws InterruptedException {
        RateLimitedWorkQueue<String> queue = new RateLimitedWorkQueue<>();
        queue.add("a");
        queue.add("a");
        queue.add("b");
        queue.add("a");

        assertThat(queue.length()).isEqualTo(2);
        assertThat(queue.get()).isEqualTo("a");
        queue.done("a");
        assertThat(queue.get()).isEqualTo("b");
        queue.done("b");
        assertThat(queue.length()).isZero();
    }

    @Test
    void serializesAKeyInFlightAndQueuesAnAddMadeMeanwhile() throws InterruptedException {
        RateLimitedWorkQueue<String> queue = new RateLimitedWorkQueue<>();
        queue.add("a");
        assertThat(queue.get()).isEqualTo("a");

        queue.add("a"); // in flight: remembered, not handed out again yet
        assertThat(queue.length()).isZero();
        assertThat(queue.inFlight()).isEqualTo(1);

        queue.done("a");
        assertThat(queue.length()).isEqualTo(1);
        assertThat(queue.get()).isEqualTo("a");
        queue.done("a");
    }

    @Test
    void doesNotQueueAKeyDoneWithoutAnAddMeanwhile() throws InterruptedException {
        RateLimitedWorkQueue<String> queue = new RateLimitedWorkQueue<>();
        queue.add("a");
        queue.get();
        queue.done("a");
        assertThat(queue.length()).isZero();
        assertThat(queue.inFlight()).isZero();
    }

    @Test
    void backoffGrowsFromTheBaseAndIsForgotten() {
        RateLimitedWorkQueue<String> queue = new RateLimitedWorkQueue<>();
        assertThat(queue.numRequeues("a")).isZero();

        queue.addRateLimited("a");
        queue.addRateLimited("a");
        queue.addRateLimited("a");
        assertThat(queue.numRequeues("a")).isEqualTo(3);

        queue.forget("a");
        assertThat(queue.numRequeues("a")).isZero();
    }

    @Test
    void backoffDelaysDoubleAndCapAtTheMaximum() {
        ExponentialBackoff<String> backoff = new ExponentialBackoff<>();
        assertThat(backoff.when("a")).isEqualTo(Duration.ofMillis(5));
        assertThat(backoff.when("a")).isEqualTo(Duration.ofMillis(10));
        assertThat(backoff.when("a")).isEqualTo(Duration.ofMillis(20));
        for (int i = 0; i < 60; i++) {
            backoff.when("a");
        }
        assertThat(backoff.when("a")).isEqualTo(ExponentialBackoff.MAX);
        assertThat(backoff.when("other")).isEqualTo(Duration.ofMillis(5)); // per item
    }

    @Test
    void addAfterAcceptsADelayBeyondNanosecondRange() {
        RateLimitedWorkQueue<String> queue = new RateLimitedWorkQueue<>();
        queue.addAfter("never", Duration.ofDays(365_000));

        assertThat(queue.delayedCount()).isEqualTo(1);
        assertThat(queue.length()).isZero();
    }

    @Test
    void addAfterHandsTheKeyOutOnlyWhenItsDelayHasPassed() throws InterruptedException {
        RateLimitedWorkQueue<String> queue = new RateLimitedWorkQueue<>();
        queue.addAfter("late", Duration.ofMillis(150));
        assertThat(queue.delayedCount()).isEqualTo(1);
        assertThat(queue.length()).isZero();

        long start = System.nanoTime();
        assertThat(queue.get()).isEqualTo("late");
        assertThat(System.nanoTime() - start)
                .isGreaterThanOrEqualTo(Duration.ofMillis(120).toNanos());
        queue.done("late");
    }

    @Test
    void addRateLimitedRequeuesAfterTheBackoffDelay() throws InterruptedException {
        RateLimitedWorkQueue<String> queue = new RateLimitedWorkQueue<>();
        queue.addRateLimited("a");
        assertThat(queue.delayedCount()).isEqualTo(1);
        assertThat(queue.get()).isEqualTo("a");
        queue.done("a");
    }

    @Test
    void getBlocksUntilAKeyArrivesFromAnotherThread() throws Exception {
        RateLimitedWorkQueue<String> queue = new RateLimitedWorkQueue<>();
        AtomicReference<String> got = new AtomicReference<>();
        CountDownLatch done = new CountDownLatch(1);
        Thread taker = Thread.ofVirtual().start(() -> {
            try {
                got.set(queue.get());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                done.countDown();
            }
        });
        Thread.sleep(50);
        assertThat(got.get()).isNull();
        queue.add("wake");
        assertThat(done.await(5, TimeUnit.SECONDS)).isTrue();
        assertThat(got.get()).isEqualTo("wake");
        taker.join();
    }

    @Test
    void shutDownDropsDelayedKeysRefusesAddsAndEndsGet() throws InterruptedException {
        RateLimitedWorkQueue<String> queue = new RateLimitedWorkQueue<>();
        queue.add("queued");
        queue.addAfter("delayed", LONG);
        queue.shutDown();

        assertThat(queue.isShuttingDown()).isTrue();
        assertThat(queue.delayedCount()).isZero();
        queue.add("refused");
        assertThat(queue.get()).isEqualTo("queued"); // ready keys drain first
        queue.done("queued");
        assertThat(queue.get()).isNull();
    }

    @Test
    void reportsTheDepthOfReadyKeys() throws InterruptedException {
        List<Integer> depths = new ArrayList<>();
        RateLimitedWorkQueue<String> queue = new RateLimitedWorkQueue<>(new ExponentialBackoff<>(), depths::add);
        queue.add("a");
        queue.add("b");
        queue.get();
        queue.done("a");
        assertThat(depths).containsExactly(1, 2, 1, 1);
        queue.get();
        queue.done("b");
    }
}
