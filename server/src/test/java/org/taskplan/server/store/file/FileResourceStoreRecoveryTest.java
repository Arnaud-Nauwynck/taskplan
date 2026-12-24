package org.taskplan.server.store.file;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.taskplan.server.core.Event;
import org.taskplan.server.core.ListQuery;
import org.taskplan.server.core.Mutation;
import org.taskplan.server.core.Resource;
import org.taskplan.server.core.ResourceKey;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

class FileResourceStoreRecoveryTest {

    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-12-19T09:00:00Z"), ZoneOffset.UTC);
    private static final JsonMapper JSON = JsonMapper.builder().build();

    @TempDir
    Path dir;

    private static Resource task(String id, String body) {
        ObjectNode node = (ObjectNode) JSON.readTree(body);
        Instant t = CLOCK.instant();
        return new Resource("task", "proj", id, 0, t, t, "agent-1", "agent-1", java.util.Map.of(), null, node);
    }

    @Test
    void acknowledgedWritesSurviveReopenWithSameVersionsAndDayCounters() {
        List<Resource> expected = new ArrayList<>();
        try (FileResourceStore store = new FileResourceStore(dir, CLOCK)) {
            for (int i = 0; i < 5; i++) {
                store.create(task("t" + i, "{\"n\":" + i + "}"));
            }
            store.update(task("t1", "{\"n\":100}"), 2L);
            store.delete(ResourceKey.of(task("t3", "{}")), null);
            store.nextDayId(LocalDate.parse("2026-12-19"));
            store.compact(1);
            expected.addAll(store.list(ListQuery.all("task")).items());
        }
        try (FileResourceStore reopened = new FileResourceStore(dir, CLOCK)) {
            assertThat(reopened.currentRevision()).isEqualTo(7);
            assertThat(reopened.list(ListQuery.all("task")).items()).isEqualTo(expected);
            assertThat(reopened.nextDayId(LocalDate.parse("2026-12-19"))).isEqualTo("2026-12-19:2");
            assertThatThrownBy(() -> reopened.watch(0, e -> {})).hasMessageContaining("compacted");
        }
    }

    @Test
    void replayedModificationsKeepTheStateBeforeTheChange() {
        Resource before;
        try (FileResourceStore store = new FileResourceStore(dir, CLOCK)) {
            before = store.create(task("t", "{\"status\":\"started\"}"));
            store.update(task("t", "{\"status\":\"unstarted\"}"), before.version());
        }
        try (FileResourceStore reopened = new FileResourceStore(dir, CLOCK)) {
            List<Event> events = new ArrayList<>();
            reopened.watch(before.version(), events::add);
            assertThat(events).hasSize(1);
            assertThat(events.getFirst().previous()).isEqualTo(before);
        }
    }

    @Test
    void concurrentWritersAreAllDurableAfterReopen() throws Exception {
        int threads = 16;
        int perThread = 25;
        List<Future<?>> futures = new ArrayList<>();
        try (FileResourceStore store = new FileResourceStore(dir, CLOCK);
                ExecutorService pool = Executors.newFixedThreadPool(threads)) {
            CountDownLatch start = new CountDownLatch(1);
            for (int t = 0; t < threads; t++) {
                int thread = t;
                futures.add(pool.submit(() -> {
                    start.await();
                    for (int i = 0; i < perThread; i++) {
                        store.create(task("w" + thread + "-" + i, "{}"));
                    }
                    return null;
                }));
            }
            start.countDown();
            for (Future<?> f : futures) {
                f.get();
            }
        }
        try (FileResourceStore reopened = new FileResourceStore(dir, CLOCK)) {
            assertThat(reopened.currentRevision()).isEqualTo(threads * perThread);
            assertThat(reopened.list(ListQuery.all("task")).items()).hasSize(threads * perThread);
        }
    }

    @Test
    void logRotatesToNewSegmentsAndReplaysAllOfThem() throws IOException {
        try (FileResourceStore store = new FileResourceStore(dir, CLOCK, 200)) {
            for (int i = 0; i < 40; i++) {
                store.create(task("r" + i, "{\"pad\":\"xxxxxxxxxxxxxxxxxxxxxxxx\"}"));
            }
        }
        try (Stream<Path> files = Files.list(dir.resolve("log"))) {
            assertThat(files.count()).isGreaterThan(1);
        }
        try (FileResourceStore reopened = new FileResourceStore(dir, CLOCK, 200)) {
            assertThat(reopened.currentRevision()).isEqualTo(40);
            assertThat(reopened.list(ListQuery.all("task")).items()).hasSize(40);
        }
    }

    @Test
    void tornLastLineIsTruncatedAndTheCompleteBatchesBeforeItSurvive() throws IOException {
        try (FileResourceStore store = new FileResourceStore(dir, CLOCK)) {
            store.create(task("keep", "{}"));
            store.commit(List.of(new Mutation.Create(task("half-a", "{}")), new Mutation.Create(task("half-b", "{}"))));
        }
        Path segment = dir.resolve("log").resolve("00000001.jsonl");
        long size = Files.size(segment);
        try (var channel = java.nio.channels.FileChannel.open(segment, java.nio.file.StandardOpenOption.WRITE)) {
            channel.truncate(size - 10); // cut the batch line in the middle, as a crash during write would
        }
        try (FileResourceStore reopened = new FileResourceStore(dir, CLOCK)) {
            // the torn batch was never acknowledged: all of it is dropped, not half of it
            assertThat(reopened.list(ListQuery.all("task")).items())
                    .extracting(Resource::id)
                    .containsExactly("keep");
            assertThat(reopened.currentRevision()).isEqualTo(1);
            reopened.create(task("after", "{}"));
        }
        try (FileResourceStore again = new FileResourceStore(dir, CLOCK)) {
            assertThat(again.list(ListQuery.all("task")).items()).hasSize(2);
        }
    }

    @Test
    void corruptLineBeforeTheTailFailsTheStart() throws IOException {
        try (FileResourceStore store = new FileResourceStore(dir, CLOCK)) {
            store.create(task("a", "{}"));
            store.create(task("b", "{}"));
        }
        Path segment = dir.resolve("log").resolve("00000001.jsonl");
        String text = Files.readString(segment);
        Files.writeString(segment, text.replaceFirst("\\{\"kind\"", "{\"kind\":\"??\","));
        assertThatThrownBy(() -> new FileResourceStore(dir, CLOCK))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("corrupt event log");
    }

    @Test
    void secondStoreOnTheSameDirectoryIsRefused() {
        try (FileResourceStore first = new FileResourceStore(dir, CLOCK)) {
            assertThatThrownBy(() -> new FileResourceStore(dir, CLOCK))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("in use");
            first.create(task("still-works", "{}"));
        }
    }

    @Test
    void writesAfterCloseFail() {
        FileResourceStore store = new FileResourceStore(dir, CLOCK);
        store.close();
        assertThatThrownBy(() -> store.create(task("late", "{}"))).isInstanceOf(IllegalStateException.class);
    }
}
