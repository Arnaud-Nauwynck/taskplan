package org.taskplan.server.store.file;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.taskplan.server.core.AuditQuery;
import org.taskplan.server.core.Event;
import org.taskplan.server.core.ListQuery;
import org.taskplan.server.core.Mutation;
import org.taskplan.server.core.Resource;
import org.taskplan.server.core.ResourceKey;
import tools.jackson.databind.json.JsonMapper;

/** Reads never hand out a write that is not durable yet. */
@Timeout(value = 30, unit = TimeUnit.SECONDS)
class FileResourceStoreDurabilityTest {

    private static final Instant NOW = Instant.parse("2026-12-23T10:00:00Z");
    private static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);
    private static final JsonMapper JSON = JsonMapper.builder().build();

    @TempDir
    Path dir;

    private static Resource task(String id) {
        return new Resource(
                "task", "proj", id, 0, NOW, NOW, "agent-1", "agent-1", Map.of(), null, JSON.createObjectNode());
    }

    /** Holds every fsync until released. */
    private static final class Gate implements GroupCommitSyncer.SyncProbe {
        final CountDownLatch entered = new CountDownLatch(1);
        final CountDownLatch open = new CountDownLatch(1);

        @Override
        public void beforeForce() throws IOException {
            entered.countDown();
            try {
                open.await();
            } catch (InterruptedException e) {
                throw new IOException(e);
            }
        }
    }

    @Test
    void readsOfAPendingWriteWaitForItsFsync() throws Exception {
        try (FileResourceStore store = new FileResourceStore(dir, CLOCK)) {
            store.create(task("old"));
            Gate gate = new Gate();
            store.syncProbe(gate);
            CompletableFuture<Resource> write = CompletableFuture.supplyAsync(() -> store.create(task("new")));
            gate.entered.await();

            // untouched by the pending write: served at once
            assertThat(store.get(ResourceKey.of(task("old")))).isPresent();
            assertThat(store.currentRevision()).isEqualTo(1);
            assertThat(store.audit(new AuditQuery(null, null, null, null, null, 10, null))
                            .items())
                    .hasSize(1);
            var read = CompletableFuture.supplyAsync(() -> store.get(ResourceKey.of(task("new"))));
            var list = CompletableFuture.supplyAsync(() -> store.list(ListQuery.all("task")));
            var ids = CompletableFuture.supplyAsync(() -> store.withId("task", "new"));
            assertThatThrownBy(() -> CompletableFuture.anyOf(read, list, ids).get(200, TimeUnit.MILLISECONDS))
                    .isInstanceOf(java.util.concurrent.TimeoutException.class);

            gate.open.countDown();
            write.join();
            assertThat(read.join()).isPresent();
            assertThat(list.join().items()).hasSize(2);
            assertThat(list.join().revision()).isEqualTo(2);
            assertThat(ids.join()).hasSize(1);
        }
    }

    @Test
    void guardsAndListenersReadTheLatestStateWithoutWaiting() throws Exception {
        try (FileResourceStore store = new FileResourceStore(dir, CLOCK)) {
            List<Boolean> seenByListener = new ArrayList<>();
            Gate gate = new Gate();
            store.syncProbe(gate);
            store.watch(
                    0,
                    (Event event) -> seenByListener.add(
                            store.get(ResourceKey.of(task("second"))).isPresent()));
            var first = CompletableFuture.supplyAsync(() -> store.create(task("first")));
            gate.entered.await();

            List<Boolean> seenByGuard = new ArrayList<>();
            var second = CompletableFuture.supplyAsync(() -> store.commit(
                    List.of(new Mutation.Create(task("second"))),
                    () -> seenByGuard.add(
                            store.get(ResourceKey.of(task("first"))).isPresent())));
            while (seenByGuard.isEmpty()) {
                Thread.sleep(1);
            }

            gate.open.countDown();
            first.join();
            second.join();
            assertThat(seenByGuard).containsExactly(true);
            assertThat(seenByListener).containsExactly(true, true);
        }
    }

    @Test
    void afterAFailedFsyncReadsNeverReturnTheLostWrite() {
        try (FileResourceStore store = new FileResourceStore(dir, CLOCK)) {
            store.create(task("kept"));
            store.create(new Resource(
                    "note", "proj", "n", 0, NOW, NOW, "agent-1", "agent-1", Map.of(), null, JSON.createObjectNode()));
            store.syncProbe(() -> {
                throw new IOException("disk gone");
            });
            assertThatThrownBy(() -> store.create(task("lost"))).isInstanceOf(UncheckedIOException.class);

            assertThatThrownBy(() -> store.get(ResourceKey.of(task("lost")))).isInstanceOf(UncheckedIOException.class);
            assertThatThrownBy(() -> store.list(ListQuery.all("task"))).isInstanceOf(UncheckedIOException.class);
            assertThatThrownBy(() -> store.withId("task", "lost")).isInstanceOf(UncheckedIOException.class);
            assertThat(store.get(ResourceKey.of(task("kept")))).isPresent();
            assertThat(store.list(ListQuery.all("note")).items()).hasSize(1);
            assertThat(store.currentRevision()).isEqualTo(2);
            assertThat(store.audit(new AuditQuery(null, null, null, null, null, 10, null))
                            .items())
                    .hasSize(2);
            List<Event> replayed = new ArrayList<>();
            store.watch(0, replayed::add);
            assertThat(replayed).extracting(Event::version).containsExactly(1L, 2L);
            assertThatThrownBy(() -> store.create(task("more"))).isInstanceOf(UncheckedIOException.class);
        }
    }
}
