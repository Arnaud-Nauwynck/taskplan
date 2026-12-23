package org.taskplan.server.store.file;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.taskplan.server.core.Mutation;
import org.taskplan.server.core.Resource;
import tools.jackson.databind.json.JsonMapper;

/**
 * Benchmark of opening watches near the head of a long history: 500 watchers (the PRD target) on 200k retained events.
 * The start is found by binary search, so the cost does not grow with the history. The budget is loose so that a busy
 * build does not make it flaky; a scan of the history per watcher is far above it.
 */
class WatchReplayBenchmarkTest {

    private static final int EVENTS = 200_000;
    private static final int BATCH = 5_000;
    private static final int WATCHERS = 500;
    private static final long MAX_TOTAL_MS = 250;
    private static final Instant NOW = Instant.parse("2026-12-23T10:00:00Z");

    @TempDir
    Path dir;

    @Test
    void openingWatchesDoesNotScanTheHistory() {
        try (FileResourceStore store = new FileResourceStore(dir, Clock.fixed(NOW, ZoneOffset.UTC))) {
            var body = JsonMapper.builder().build().createObjectNode();
            for (int start = 0; start < EVENTS; start += BATCH) {
                List<Mutation> batch = new ArrayList<>(BATCH);
                for (int i = start; i < start + BATCH; i++) {
                    batch.add(new Mutation.Create(
                            new Resource("task", "a", "t" + i, 0, NOW, NOW, "u", "u", Map.of(), null, body)));
                }
                store.commit(batch);
            }
            AtomicLong delivered = new AtomicLong();
            long start = System.nanoTime();
            for (int i = 0; i < WATCHERS; i++) {
                store.watch(EVENTS - 10, event -> delivered.incrementAndGet()).close();
            }
            long millis = (System.nanoTime() - start) / 1_000_000;
            System.out.printf("%d watches over %d events: %d ms%n", WATCHERS, EVENTS, millis);
            assertThat(delivered).hasValue(10L * WATCHERS);
            assertThat(millis).isLessThan(MAX_TOTAL_MS);
        }
    }
}
