package org.taskplan.server.store.file;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.FileTime;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.taskplan.server.core.ApiExceptions.GoneException;
import org.taskplan.server.core.Event;
import org.taskplan.server.core.ListQuery;
import org.taskplan.server.core.Mutation;
import org.taskplan.server.core.Resource;
import org.taskplan.server.core.ResourceKey;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

class FileResourceStoreSnapshotTest {

    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-12-19T09:00:00Z"), ZoneOffset.UTC);
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final String PAD_BODY = "{\"pad\":\"xxxxxxxxxxxxxxxxxxxxxxxx\"}";
    private static final long SMALL_SEGMENTS = 200;

    @TempDir
    Path dir;

    private static Resource task(String id, String body) {
        ObjectNode node = (ObjectNode) JSON.readTree(body);
        Instant t = CLOCK.instant();
        return new Resource("task", "proj", id, 0, t, t, "agent-1", "agent-1", Map.of(), null, node);
    }

    private static FileResourceStore.Options options(
            long segmentBytes, long snapshotEvery, boolean onClose, long retainRevisions) {
        return new FileResourceStore.Options(segmentBytes, snapshotEvery, onClose, retainRevisions, null, null);
    }

    private long snapshotFiles() throws IOException {
        try (Stream<Path> files = Files.list(dir)) {
            return files.filter(p -> p.getFileName().toString().startsWith("snapshot-"))
                    .count();
        }
    }

    @Test
    void restartLoadsSnapshotAndReplaysTheLogTail() {
        List<Resource> expected;
        try (FileResourceStore store = new FileResourceStore(dir, CLOCK, options(SMALL_SEGMENTS, 0, false, 0))) {
            for (int i = 0; i < 10; i++) {
                store.create(task("t" + i, "{\"n\":" + i + "}"));
            }
            store.nextDayId(LocalDate.parse("2026-12-19"));
            store.snapshot();
            store.update(task("t1", "{\"n\":100}"), 2L);
            store.delete(ResourceKey.of(task("t3", "{}")), null);
            store.create(task("late", PAD_BODY));
            expected = store.list(ListQuery.all("task")).items();
        }
        try (FileResourceStore reopened = new FileResourceStore(dir, CLOCK, options(SMALL_SEGMENTS, 0, false, 0))) {
            assertThat(reopened.currentRevision()).isEqualTo(13);
            assertThat(reopened.list(ListQuery.all("task")).items()).isEqualTo(expected);
            assertThat(reopened.nextDayId(LocalDate.parse("2026-12-19"))).isEqualTo("2026-12-19:2");
            List<Event> replayed = new ArrayList<>();
            reopened.watch(0, replayed::add).close();
            assertThat(replayed).hasSize(13);
        }
    }

    @Test
    void corruptLatestSnapshotFallsBackToThePreviousOne() throws IOException {
        List<Resource> expected;
        try (FileResourceStore store = new FileResourceStore(dir, CLOCK, options(SMALL_SEGMENTS, 0, false, 0))) {
            for (int i = 0; i < 10; i++) {
                store.create(task("a" + i, PAD_BODY));
            }
            store.snapshot();
            for (int i = 0; i < 5; i++) {
                store.create(task("b" + i, PAD_BODY));
            }
            store.snapshot();
            for (int i = 0; i < 5; i++) {
                store.create(task("c" + i, PAD_BODY));
            }
            expected = store.list(ListQuery.all("task")).items();
        }
        Path newest = dir.resolve("snapshot-000000000015.json");
        try (FileChannel channel = FileChannel.open(newest, StandardOpenOption.WRITE)) {
            channel.truncate(Files.size(newest) / 2); // a torn snapshot: it must not be trusted
        }
        try (FileResourceStore reopened = new FileResourceStore(dir, CLOCK, options(SMALL_SEGMENTS, 0, false, 0))) {
            assertThat(reopened.currentRevision()).isEqualTo(20);
            assertThat(reopened.list(ListQuery.all("task")).items()).isEqualTo(expected);
        }
    }

    @Test
    void pruningDropsCoveredSegmentsAndWatchesBeforeThemAreGone() throws IOException {
        List<Path> archived = new ArrayList<>();
        FileResourceStore.Options pruning =
                new FileResourceStore.Options(SMALL_SEGMENTS, 0, false, 5, null, archived::add);
        List<Resource> expected;
        try (FileResourceStore store = new FileResourceStore(dir, CLOCK, pruning)) {
            for (int i = 0; i < 30; i++) {
                store.create(task("p" + i, PAD_BODY));
            }
            store.snapshot();
            for (int i = 30; i < 60; i++) {
                store.create(task("p" + i, PAD_BODY));
            }
            store.snapshot(); // two snapshots now: the older one bounds the deletion
            assertThat(archived)
                    .isNotEmpty()
                    .allSatisfy(p -> assertThat(p.getFileName().toString()).endsWith(".jsonl"));
            try (Stream<Path> files = Files.list(dir.resolve("log"))) {
                assertThat(files.map(p -> p.getFileName().toString())).noneMatch(n -> n.equals("00000001.jsonl"));
            }
            assertThatThrownBy(() -> store.watch(0, e -> {})).isInstanceOf(GoneException.class);
            store.nextDayId(LocalDate.parse("2026-12-19"));
            store.create(task("p60", PAD_BODY));
            expected = store.list(ListQuery.all("task")).items();
        }
        try (FileResourceStore reopened = new FileResourceStore(dir, CLOCK, pruning)) {
            assertThat(reopened.currentRevision()).isEqualTo(61);
            assertThat(reopened.list(ListQuery.all("task")).items()).isEqualTo(expected);
            assertThat(reopened.nextDayId(LocalDate.parse("2026-12-19"))).isEqualTo("2026-12-19:2");
            assertThatThrownBy(() -> reopened.watch(0, e -> {})).isInstanceOf(GoneException.class);
            List<Event> recent = new ArrayList<>();
            reopened.watch(60, recent::add).close();
            assertThat(recent).extracting(Event::version).containsExactly(61L);
        }
    }

    @Test
    void retentionByAgeKeepsSegmentsThatAreStillRecent() throws IOException {
        List<Path> archived = new ArrayList<>();
        FileResourceStore.Options byAge =
                new FileResourceStore.Options(SMALL_SEGMENTS, 0, false, 0, Duration.ofDays(1), archived::add);
        try (FileResourceStore store = new FileResourceStore(dir, CLOCK, byAge)) {
            for (int i = 0; i < 30; i++) {
                store.create(task("r" + i, PAD_BODY));
            }
            store.snapshot();
            for (int i = 30; i < 60; i++) {
                store.create(task("r" + i, PAD_BODY));
            }
            store.snapshot();
            assertThat(archived).isEmpty(); // every segment was modified just now
            try (Stream<Path> files = Files.list(dir.resolve("log"))) {
                files.forEach(p -> {
                    try {
                        Files.setLastModifiedTime(p, FileTime.from(Instant.parse("2000-01-01T00:00:00Z")));
                    } catch (IOException e) {
                        throw new IllegalStateException(e);
                    }
                });
            }
            store.create(task("r60", PAD_BODY));
            store.snapshot();
            assertThat(archived).isNotEmpty();
        }
    }

    @Test
    void eitherRetentionLimitIsEnoughToDropASegment() {
        List<Path> archived = new ArrayList<>();
        FileResourceStore.Options both =
                new FileResourceStore.Options(SMALL_SEGMENTS, 0, false, 5, Duration.ofDays(1), archived::add);
        try (FileResourceStore store = new FileResourceStore(dir, CLOCK, both)) {
            for (int i = 0; i < 30; i++) {
                store.create(task("e" + i, PAD_BODY));
            }
            store.snapshot();
            store.create(task("last", PAD_BODY));
            store.snapshot();
            assertThat(archived).isNotEmpty(); // recent, but more than 5 revisions behind
        }
    }

    @Test
    void pruningAfterARestartKeepsTheHistoryOfTheSegmentsItKeeps() throws IOException {
        List<Path> archived = new ArrayList<>();
        FileResourceStore.Options byAge =
                new FileResourceStore.Options(SMALL_SEGMENTS, 0, false, 0, Duration.ofDays(1), archived::add);
        try (FileResourceStore store = new FileResourceStore(dir, CLOCK, byAge)) {
            for (int i = 0; i < 30; i++) {
                store.create(task("h" + i, PAD_BODY));
            }
            store.snapshot();
        }
        Files.setLastModifiedTime(
                dir.resolve("log").resolve("00000001.jsonl"), FileTime.from(Instant.parse("2000-01-01T00:00:00Z")));
        try (FileResourceStore reopened = new FileResourceStore(dir, CLOCK, byAge)) {
            reopened.create(task("after", PAD_BODY));
            reopened.snapshot();
            assertThat(archived).extracting(p -> p.getFileName().toString()).containsExactly("00000001.jsonl");
            // only the first segment's events are gone, not everything up to the snapshot loaded at start
            List<Event> kept = new ArrayList<>();
            reopened.watch(20, kept::add).close();
            assertThat(kept).hasSize(11);
        }
    }

    @Test
    void snapshotsAreTakenInTheBackgroundAndOnCloseWithoutLosingWrites() throws Exception {
        int threads = 8;
        int perThread = 100;
        List<Future<?>> futures = new ArrayList<>();
        try (FileResourceStore store = new FileResourceStore(dir, CLOCK, options(SMALL_SEGMENTS, 50, true, 0));
                ExecutorService pool = Executors.newFixedThreadPool(threads)) {
            CountDownLatch start = new CountDownLatch(1);
            for (int t = 0; t < threads; t++) {
                int thread = t;
                futures.add(pool.submit(() -> {
                    start.await();
                    for (int i = 0; i < perThread; i++) {
                        store.create(task("w" + thread + "-" + i, PAD_BODY));
                    }
                    return null;
                }));
            }
            start.countDown();
            for (Future<?> f : futures) {
                f.get();
            }
        }
        assertThat(snapshotFiles()).isPositive();
        try (FileResourceStore reopened = new FileResourceStore(dir, CLOCK, options(SMALL_SEGMENTS, 0, false, 0))) {
            assertThat(reopened.currentRevision()).isEqualTo(threads * perThread);
            assertThat(reopened.list(ListQuery.all("task")).items()).hasSize(threads * perThread);
        }
    }

    @Test
    void snapshotWithNothingNewWritesNothing() throws IOException {
        try (FileResourceStore store = new FileResourceStore(dir, CLOCK, options(SMALL_SEGMENTS, 0, false, 0))) {
            store.create(task("only", "{}"));
            store.snapshot();
            store.snapshot();
        }
        assertThat(snapshotFiles()).isEqualTo(1);
    }

    @Test
    void plainConstructorWritesNoSnapshotOnClose() throws IOException {
        try (FileResourceStore store = new FileResourceStore(dir, CLOCK)) {
            store.create(task("z", "{}"));
        }
        assertThat(snapshotFiles()).isZero();
    }

    @Test
    void batchesStayAtomicAcrossASnapshot() {
        try (FileResourceStore store = new FileResourceStore(dir, CLOCK, options(SMALL_SEGMENTS, 0, false, 0))) {
            store.commit(List.of(new Mutation.Create(task("x", "{}")), new Mutation.Create(task("y", "{}"))));
            store.snapshot();
        }
        try (FileResourceStore reopened = new FileResourceStore(dir, CLOCK, options(SMALL_SEGMENTS, 0, false, 0))) {
            assertThat(reopened.list(ListQuery.all("task")).items())
                    .extracting(Resource::id)
                    .containsExactly("x", "y");
            assertThat(reopened.currentRevision()).isEqualTo(2);
        }
    }
}
