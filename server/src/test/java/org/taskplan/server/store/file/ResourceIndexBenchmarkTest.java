package org.taskplan.server.store.file;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.taskplan.server.core.ListQuery;
import org.taskplan.server.core.ListResult;
import org.taskplan.server.core.Mutation;
import org.taskplan.server.core.Resource;
import org.taskplan.server.core.Selectors.LabelSelector;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * Benchmark of the file backend's indexed list: a label selector over 100k tasks. The target is a median under 10 ms on
 * an idle machine (measured ~1.3 ms). The assertion uses a looser budget of {@link #MAX_MEDIAN_MS} so that CPU or GC
 * contention from other tests in the same full build does not make it flaky; it still fails on a real regression such
 * as a lost index (a full scan is far above that budget). Prints the timings so the numbers can be recorded.
 */
class ResourceIndexBenchmarkTest {

    private static final int TASKS = 100_000;
    private static final int BATCH = 5_000;
    private static final int WARM_UP = 20;
    private static final int RUNS = 60;
    private static final long MAX_MEDIAN_MS = 50;
    private static final Instant NOW = Instant.parse("2026-12-22T10:00:00Z");
    private static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);
    private static final JsonMapper JSON = JsonMapper.builder().build();

    @TempDir
    Path dir;

    @Test
    void readyLabelListOver100kTasksIsIndexedFast() {
        try (FileResourceStore store = new FileResourceStore(dir, CLOCK)) {
            store.declareIndexes(ResourceIndexConsistencyTest.TASK);
            long loadStart = System.nanoTime();
            load(store);
            System.out.printf("load of %d tasks: %d ms%n", TASKS, (System.nanoTime() - loadStart) / 1_000_000);

            // one task in a hundred is ready: the selective case the index is for
            ListQuery ready =
                    new ListQuery("task", Set.of(), false, LabelSelector.parse("ready=true"), null, List.of(), 0, null);
            ListResult result = store.list(ready);
            assertThat(result.items()).hasSize(TASKS / 100);

            long median = medianNanos(store, ready);
            System.out.printf(
                    "list labelSelector=ready=true over %d tasks (%d ready): median %.3f ms%n",
                    TASKS, TASKS / 100, median / 1e6);
            assertThat(median).isLessThan(MAX_MEDIAN_MS * 1_000_000L);
        }
    }

    private static void load(FileResourceStore store) {
        for (int start = 0; start < TASKS; start += BATCH) {
            List<Mutation> batch = new ArrayList<>(BATCH);
            for (int i = start; i < Math.min(TASKS, start + BATCH); i++) {
                batch.add(new Mutation.Create(task(i)));
            }
            store.commit(batch);
        }
    }

    private static Resource task(int i) {
        ObjectNode body = JSON.createObjectNode();
        body.put("status", i % 3 == 0 ? "done" : "todo");
        body.put("priority", i % 5);
        return new Resource(
                "task",
                i % 2 == 0 ? "a" : "b",
                "t" + i,
                0,
                NOW,
                NOW,
                "agent-1",
                "agent-1",
                Map.of("ready", i % 100 == 0 ? "true" : "false"),
                null,
                body);
    }

    private static long medianNanos(FileResourceStore store, ListQuery query) {
        for (int i = 0; i < WARM_UP; i++) {
            store.list(query);
        }
        long[] times = new long[RUNS];
        for (int i = 0; i < RUNS; i++) {
            long start = System.nanoTime();
            store.list(query);
            times[i] = System.nanoTime() - start;
        }
        Arrays.sort(times);
        return times[RUNS / 2];
    }
}
