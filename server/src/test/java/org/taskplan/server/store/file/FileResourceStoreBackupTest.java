package org.taskplan.server.store.file;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.taskplan.server.core.Event;
import org.taskplan.server.core.ListQuery;
import org.taskplan.server.core.Resource;
import org.taskplan.server.core.ResourceKey;
import org.taskplan.server.core.ResourceStore;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * The backup procedure (PRD-technical.md, Backup and restore): a snapshot taken under write load, then a copy of the data
 * directory that starts with the snapshot file. The restored store must hold exactly the state of the committed history up to
 * its own revision, which is at least the backup revision.
 */
class FileResourceStoreBackupTest {

    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-12-22T09:00:00Z"), ZoneOffset.UTC);
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final String PAD_BODY = "{\"pad\":\"xxxxxxxxxxxxxxxxxxxxxxxx\"}";
    private static final long SMALL_SEGMENTS = 300;
    private static final int WRITES = 600;

    @TempDir
    Path root;

    private static Resource task(String id, String body) {
        ObjectNode node = (ObjectNode) JSON.readTree(body);
        Instant t = CLOCK.instant();
        return new Resource("task", "proj", id, 0, t, t, "agent-1", "agent-1", Map.of(), null, node);
    }

    private static FileResourceStore.Options options() {
        return new FileResourceStore.Options(SMALL_SEGMENTS, 50, false, 0, null, null);
    }

    @Test
    void backupTakenUnderWriteLoadRestoresTheStateUpToItsRevision() throws Exception {
        Path live = Files.createDirectories(root.resolve("live"));
        Path backup = root.resolve("backup");
        List<Event> history = new ArrayList<>();
        AtomicReference<Throwable> failure = new AtomicReference<>();
        long backupRevision;
        try (FileResourceStore store = new FileResourceStore(live, CLOCK, options())) {
            ResourceStore.Subscription recorder = store.watch(0, event -> {
                synchronized (history) {
                    history.add(event);
                }
            });
            Thread writer = new Thread(() -> writeLoad(store, failure), "backup-test-writer");
            writer.start();
            awaitWrites(history, 200);
            backupRevision = store.snapshot();
            copyLikeBackupTool(live, backup, backupRevision);
            writer.join();
            recorder.close();
            assertThat(failure.get()).isNull();
        }
        List<Event> committed;
        synchronized (history) {
            committed = List.copyOf(history);
        }
        assertThat(committed).isNotEmpty();
        try (FileResourceStore restored = new FileResourceStore(backup, CLOCK, options())) {
            long restoredRevision = restored.currentRevision();
            assertThat(restoredRevision).isGreaterThanOrEqualTo(backupRevision);
            Map<ResourceKey, Resource> expected = stateAt(committed, restoredRevision);
            Map<ResourceKey, Resource> actual = new HashMap<>();
            for (Resource resource : restored.list(ListQuery.all("task")).items()) {
                actual.put(ResourceKey.of(resource), resource);
            }
            assertThat(actual).isEqualTo(expected);
        }
    }

    /** Creates a task per step and deletes the one five steps back, with an update every third step. */
    private static void writeLoad(FileResourceStore store, AtomicReference<Throwable> failure) {
        try {
            for (int i = 0; i < WRITES; i++) {
                store.create(task("w" + i, PAD_BODY));
                if (i >= 5) {
                    store.delete(ResourceKey.of(task("w" + (i - 5), "{}")), null);
                }
                if (i % 3 == 0 && i >= 1) {
                    store.update(task("w" + (i - 1), "{\"n\":" + i + "}"), null);
                }
            }
        } catch (Throwable t) {
            failure.set(t);
        }
    }

    private static void awaitWrites(List<Event> history, int count) throws InterruptedException {
        long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(30);
        while (true) {
            synchronized (history) {
                if (history.size() >= count) {
                    return;
                }
            }
            if (System.nanoTime() > deadline) {
                throw new IllegalStateException("writer made no progress");
            }
            Thread.sleep(1);
        }
    }

    /** Mirrors the CLI copy: the snapshot file for the revision first, then every other file except the lock and temp files. */
    private static void copyLikeBackupTool(Path live, Path backup, long revision) throws IOException {
        Files.createDirectories(backup);
        Path snapshot = live.resolve(String.format("snapshot-%012d.json", revision));
        if (Files.isRegularFile(snapshot)) {
            Files.copy(snapshot, backup.resolve(snapshot.getFileName()));
        }
        List<Path> files;
        try (Stream<Path> paths = Files.walk(live)) {
            files = paths.filter(Files::isRegularFile).sorted().toList();
        }
        for (Path file : files) {
            String name = live.relativize(file).toString();
            if (file.equals(snapshot) || name.equals("LOCK") || name.endsWith(".tmp")) {
                continue;
            }
            try {
                Files.createDirectories(backup.resolve(live.relativize(file)).getParent());
                Files.copy(file, backup.resolve(live.relativize(file)));
            } catch (NoSuchFileException e) {
                // removed by log retention during the copy: covered by a snapshot that is copied
            }
        }
    }

    /** The resources after applying every event with a revision up to {@code revision}, in order. */
    private static Map<ResourceKey, Resource> stateAt(List<Event> events, long revision) {
        Map<ResourceKey, Resource> state = new HashMap<>();
        for (Event event : events) {
            if (event.version() > revision) {
                break;
            }
            if (event.type() == Event.EventType.DELETED) {
                state.remove(event.key());
            } else {
                state.put(event.key(), event.object());
            }
        }
        return state;
    }
}
