package org.taskplan.server.core;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.json.JsonMapper;

class IdempotencyCacheTest {

    /** A clock the test moves by hand. */
    private static final class MutableClock extends Clock {
        private Instant now = Instant.parse("2026-12-21T10:00:00Z");

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }

        void advance(Duration by) {
            now = now.plus(by);
        }
    }

    private static Resource resource(String id) {
        Instant now = Instant.parse("2026-12-21T10:00:00Z");
        return new Resource(
                "task",
                "proj",
                id,
                1,
                now,
                now,
                "anonymous",
                "anonymous",
                Map.of(),
                null,
                JsonMapper.builder().build().createObjectNode());
    }

    @Test
    void remembersTheFirstResultUntilTheTtlPasses() {
        MutableClock clock = new MutableClock();
        IdempotencyCache cache = new IdempotencyCache(clock, Duration.ofHours(24));
        cache.record("anonymous", "k", "fp", resource("2026-12-21:1"));

        clock.advance(Duration.ofHours(23));
        assertThat(cache.find("anonymous", "k"))
                .map(IdempotencyCache.Entry::fingerprint)
                .hasValue("fp");

        clock.advance(Duration.ofHours(2));
        assertThat(cache.find("anonymous", "k")).isEmpty();
    }

    @Test
    void keysAreScopedByPrincipal() {
        IdempotencyCache cache = new IdempotencyCache(new MutableClock(), Duration.ofHours(24));
        cache.record("alice", "k", "fp", resource("2026-12-21:1"));
        assertThat(cache.find("bob", "k")).isEmpty();
    }

    @Test
    void recordsSurviveAReopenOfTheBackingFile(@TempDir Path dir) {
        Path file = dir.resolve(IdempotencyCache.FILE_NAME);
        MutableClock clock = new MutableClock();
        Resource created = resource("2026-12-21:7");
        new IdempotencyCache(clock, Duration.ofHours(24), file).record("alice", "k", "fp", created);

        // A new cache over the same file, as after a restart.
        IdempotencyCache reopened = new IdempotencyCache(clock, Duration.ofHours(24), file);
        assertThat(reopened.find("alice", "k")).hasValueSatisfying(entry -> {
            assertThat(entry.fingerprint()).isEqualTo("fp");
            assertThat(entry.resource().id()).isEqualTo("2026-12-21:7");
            assertThat(entry.resource().type()).isEqualTo("task");
            assertThat(entry.resource().plan()).isEqualTo("proj");
            assertThat(entry.resource().version()).isEqualTo(1L);
        });
        assertThat(reopened.find("bob", "k")).isEmpty();
    }

    @Test
    void expiredRecordsAreDroppedWhenTheFileIsReloaded(@TempDir Path dir) {
        Path file = dir.resolve(IdempotencyCache.FILE_NAME);
        MutableClock clock = new MutableClock();
        new IdempotencyCache(clock, Duration.ofHours(24), file).record("alice", "old", "fp", resource("a:1"));
        clock.advance(Duration.ofHours(12));
        new IdempotencyCache(clock, Duration.ofHours(24), file).record("alice", "new", "fp", resource("a:2"));
        clock.advance(Duration.ofHours(13));

        IdempotencyCache reopened = new IdempotencyCache(clock, Duration.ofHours(24), file);
        assertThat(reopened.find("alice", "old")).isEmpty();
        assertThat(reopened.find("alice", "new")).isPresent();
        // The expired line was compacted away.
        assertThat(file).content().doesNotContain("a:1").contains("a:2");
    }

    @Test
    void aTornLastLineIsIgnoredOnReload(@TempDir Path dir) throws IOException {
        Path file = dir.resolve(IdempotencyCache.FILE_NAME);
        MutableClock clock = new MutableClock();
        new IdempotencyCache(clock, Duration.ofHours(24), file).record("alice", "k", "fp", resource("a:1"));
        Files.writeString(file, "{\"principal\":\"alice\",\"key\":\"half", StandardOpenOption.APPEND);

        IdempotencyCache reopened = new IdempotencyCache(clock, Duration.ofHours(24), file);
        assertThat(reopened.find("alice", "k")).isPresent();
    }

    @Test
    void fingerprintDependsOnPlanTypeAndBody() {
        String base = IdempotencyCache.fingerprint("proj", "task", "{\"a\":1}");
        assertThat(IdempotencyCache.fingerprint("proj", "task", "{\"a\":1}")).isEqualTo(base);
        assertThat(IdempotencyCache.fingerprint("other", "task", "{\"a\":1}")).isNotEqualTo(base);
        assertThat(IdempotencyCache.fingerprint("proj", "note", "{\"a\":1}")).isNotEqualTo(base);
        assertThat(IdempotencyCache.fingerprint("proj", "task", "{\"a\":2}")).isNotEqualTo(base);
    }
}
