package org.taskplan.server.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.Test;
import org.taskplan.server.store.memory.InMemoryResourceStore;

class IdGeneratorTest {

    /** Clock whose instant the test sets explicitly. */
    static final class MutableClock extends Clock {
        private Instant now;
        private final ZoneId zone;

        MutableClock(Instant now, ZoneId zone) {
            this.now = now;
            this.zone = zone;
        }

        void set(Instant instant) {
            now = instant;
        }

        @Override
        public ZoneId getZone() {
            return zone;
        }

        @Override
        public Clock withZone(ZoneId other) {
            return new MutableClock(now, other);
        }

        @Override
        public Instant instant() {
            return now;
        }
    }

    @Test
    void sequentialIdsAreNumberedFromOneWithinADay() {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-19T09:00:00Z"), ZoneId.of("UTC"));
        IdGenerator ids = new IdGenerator(new InMemoryResourceStore(clock), clock, ZoneId.of("UTC"));

        assertThat(ids.nextId()).isEqualTo("2026-12-19:1");
        assertThat(ids.nextId()).isEqualTo("2026-12-19:2");
        assertThat(ids.nextId()).isEqualTo("2026-12-19:3");
    }

    @Test
    void counterResetsAtTheDayBoundaryOfTheConfiguredTimezone() {
        ZoneId paris = ZoneId.of("Europe/Paris");
        MutableClock clock = new MutableClock(Instant.parse("2026-12-19T22:30:00Z"), ZoneId.of("UTC"));
        IdGenerator ids = new IdGenerator(new InMemoryResourceStore(clock), clock, paris);

        // 22:30 UTC is 23:30 in Paris: still 2026-12-19 there, though UTC is still the same day too.
        assertThat(ids.nextId()).isEqualTo("2026-12-19:1");
        // 23:30 UTC is 00:30 next day in Paris while UTC is still 19th: the day boundary is the server zone's.
        clock.set(Instant.parse("2026-12-19T23:30:00Z"));
        assertThat(ids.nextId()).isEqualTo("2026-12-20:1");
        assertThat(ids.today().toString()).isEqualTo("2026-12-20");
    }

    @Test
    void utcBoundaryDiffersFromParisBoundary() {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-19T23:30:00Z"), ZoneId.of("UTC"));
        IdGenerator utc = new IdGenerator(new InMemoryResourceStore(clock), clock, ZoneId.of("UTC"));

        assertThat(utc.nextId()).isEqualTo("2026-12-19:1");
    }

    @Test
    void concurrentAllocationIsUnique() throws Exception {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-19T09:00:00Z"), ZoneId.of("UTC"));
        IdGenerator ids = new IdGenerator(new InMemoryResourceStore(clock), clock, ZoneId.of("UTC"));
        ExecutorService pool = Executors.newFixedThreadPool(8);
        List<Future<List<String>>> futures = new ArrayList<>();
        for (int t = 0; t < 8; t++) {
            futures.add(pool.submit(() -> {
                List<String> mine = new ArrayList<>();
                for (int i = 0; i < 100; i++) {
                    mine.add(ids.nextId());
                }
                return mine;
            }));
        }
        List<String> all = new ArrayList<>();
        for (Future<List<String>> f : futures) {
            all.addAll(f.get());
        }
        pool.shutdown();

        assertThat(all).hasSize(800).doesNotHaveDuplicates();
        assertThat(all).contains("2026-12-19:800");
    }

    @Test
    void shortIdsAreRejectedByTheIdRules() {
        assertThatThrownBy(() -> ResourceNames.checkId(":123")).isInstanceOf(ApiExceptions.InvalidException.class);
        assertThatThrownBy(() -> ResourceNames.checkId("2026-12-19:"))
                .isInstanceOf(ApiExceptions.InvalidException.class);
        assertThat(ResourceNames.checkId("2026-12-19:123")).isEqualTo("2026-12-19:123");
    }

    @Test
    void generatorFollowsTheInjectedClock() {
        // Guard: the generator must not depend on wall-clock time, only on the injected clock.
        MutableClock clock = new MutableClock(Instant.parse("2026-12-19T09:00:00Z"), ZoneId.of("UTC"));
        clock.set(clock.instant().plus(Duration.ofDays(1)));
        IdGenerator ids = new IdGenerator(new InMemoryResourceStore(clock), clock, ZoneId.of("UTC"));

        assertThat(ids.nextId()).isEqualTo("2026-12-20:1");
    }
}
