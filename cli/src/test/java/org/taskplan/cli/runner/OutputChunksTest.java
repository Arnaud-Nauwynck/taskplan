package org.taskplan.cli.runner;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.taskplan.client.api.ApiClient;
import org.taskplan.client.api.ApiException;
import org.taskplan.client.api.ListPage;
import org.taskplan.client.model.Resource;
import tools.jackson.databind.node.ObjectNode;

class OutputChunksTest {

    private static final int CHUNK = OutputChunks.CHUNK_BYTES;

    @TempDir
    Path dir;

    private int files;

    /** Records the artifacts created; fails the creates whose chunk number is in {@code failing}. */
    private static final class Store implements ApiClient {
        final List<ObjectNode> created = new CopyOnWriteArrayList<>();
        final List<Integer> failing = new ArrayList<>();
        final Map<String, byte[]> uploads = new HashMap<>();
        boolean noBlobs;
        /** The next creates that do not reach the server. */
        volatile int unreachable;
        /** The next creates that are applied but answered by a transport error. */
        volatile int lostResponses;

        volatile int attempts;
        /** When set, creates wait for it. */
        CountDownLatch gate;

        @Override
        public String upload(String plan, byte[] content) {
            if (noBlobs) {
                throw new UnsupportedOperationException("no blobs");
            }
            String ref = "blob-" + uploads.size();
            uploads.put(ref, content);
            return ref;
        }

        /** The bytes of a created artifact, inline or uploaded. */
        byte[] bytes(ObjectNode artifact) {
            return artifact.has("contentRef")
                    ? uploads.get(artifact.get("contentRef").stringValue())
                    : decoded(artifact);
        }

        /** The bytes of all created artifacts, in order. */
        byte[] joined() {
            ByteArrayOutputStream joined = new ByteArrayOutputStream();
            created.forEach(a -> joined.writeBytes(bytes(a)));
            return joined.toByteArray();
        }

        @Override
        public Resource get(String plan, String type, String id) {
            throw new UnsupportedOperationException();
        }

        @Override
        public ListPage list(ListOptions options) {
            List<Resource> items = new ArrayList<>();
            for (int i = 0; i < created.size(); i++) {
                Map<String, Object> fields = Map.of(
                        "taskrun",
                        created.get(i).get("taskrun").stringValue(),
                        "kind",
                        "log",
                        "chunk",
                        created.get(i).get("chunk").intValue());
                items.add(resource("artifact", "p", "2026-12-22:" + (i + 1), fields));
            }
            return new ListPage(items, 1L, null);
        }

        @Override
        public Resource create(String plan, String type, ObjectNode body) {
            if (gate != null) {
                try {
                    gate.await();
                } catch (InterruptedException e) {
                    throw new IllegalStateException(e);
                }
            }
            attempts++;
            if (unreachable > 0) {
                unreachable--;
                throw new UncheckedIOException(new IOException("connection refused"));
            }
            if (failing.contains(body.get("chunk").intValue())) {
                throw new ApiException(500, "boom", "");
            }
            created.add(body);
            if (lostResponses > 0) {
                lostResponses--;
                throw new UncheckedIOException(new IOException("connection reset"));
            }
            return resource(type, plan, "2026-12-22:" + created.size(), Map.of());
        }

        private static Resource resource(String type, String plan, String id, Map<String, Object> fields) {
            return new Resource(
                    type,
                    plan,
                    id,
                    1L,
                    Instant.EPOCH,
                    Instant.EPOCH,
                    "test",
                    "test",
                    Map.of(),
                    null,
                    null,
                    null,
                    null,
                    fields);
        }

        @Override
        public Resource patch(String plan, String type, String id, ObjectNode patch, Long expectedVersion) {
            throw new UnsupportedOperationException();
        }

        @Override
        public Resource delete(String plan, String type, String id, Long expectedVersion) {
            throw new UnsupportedOperationException();
        }

        @Override
        public ApiWatch watch(WatchOptions options) {
            throw new UnsupportedOperationException();
        }
    }

    private OutputChunks chunks(Store store, Consumer<String> onFirst, Duration retryDelay) throws IOException {
        RunnerLog log = new RunnerLog(
                new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8), Clock.systemUTC());
        return new OutputChunks(
                store, "p", "2026-12-22:1", "2026-12-22:2", log, onFirst, dir.resolve(++files + ".log"), retryDelay);
    }

    private OutputChunks chunks(Store store) throws IOException {
        return chunks(store, id -> {}, Duration.ZERO);
    }

    private static void await(BooleanSupplier condition) throws InterruptedException {
        long end = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        while (!condition.getAsBoolean()) {
            assertThat(System.nanoTime()).isLessThan(end);
            Thread.sleep(5);
        }
    }

    private static byte[] decoded(ObjectNode artifact) {
        return Base64.getDecoder().decode(artifact.get("content").stringValue());
    }

    private static byte[] text(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }

    @Test
    void fullChunksGoUpAsTheOutputComesAndTheRestAtClose() throws Exception {
        Store store = new Store();
        List<String> first = new CopyOnWriteArrayList<>();
        byte[] output = text("x".repeat(2 * CHUNK + 1000));
        try (OutputChunks chunks = chunks(store, first::add, Duration.ZERO)) {
            chunks.write(output, 0, 100 * 1024);
            assertThat(store.created).isEmpty();
            chunks.write(output, 100 * 1024, output.length - 100 * 1024);
            await(() -> store.created.size() == 2);
        }

        assertThat(store.created).hasSize(3);
        assertThat(store.created).extracting(a -> a.get("chunk").intValue()).containsExactly(0, 1, 2);
        // full chunks are uploaded, the small rest is inline
        assertThat(store.created.get(0).has("content")).isFalse();
        assertThat(store.bytes(store.created.get(0))).hasSize(CHUNK);
        assertThat(decoded(store.created.get(2))).hasSize(1000);
        assertThat(store.joined()).isEqualTo(output);
        assertThat(first).containsExactly("2026-12-22:1");
    }

    @Test
    void aServerWithoutBlobsGetsInlinePiecesUnderTheCap() throws Exception {
        Store store = new Store();
        store.noBlobs = true;
        try (OutputChunks chunks = chunks(store)) {
            chunks.write(text("y".repeat(CHUNK)));
        }

        assertThat(store.created).hasSize(4);
        assertThat(store.created).extracting(a -> a.get("chunk").intValue()).containsExactly(0, 1, 2, 3);
        assertThat(store.created).allSatisfy(a -> assertThat(decoded(a)).hasSize(OutputChunks.MAX_INLINE_BYTES));
    }

    @Test
    void theArtifactsCarryTheRunAsLabelOwnerAndReferences() throws Exception {
        Store store = new Store();
        try (OutputChunks chunks = chunks(store)) {
            chunks.write(text("hi\n"));
        }

        ObjectNode artifact = store.created.get(0);
        assertThat(artifact.get("taskrun").stringValue()).isEqualTo("2026-12-22:1");
        assertThat(artifact.get("task").stringValue()).isEqualTo("2026-12-22:2");
        assertThat(artifact.get("kind").stringValue()).isEqualTo("log");
        assertThat(artifact.get("contentEncoding").stringValue()).isEqualTo("base64");
        assertThat(artifact.get("labels").get("taskrun").stringValue()).isEqualTo("2026-12-22:1");
        assertThat(artifact.get("ownerReferences").get(0).get("type").stringValue())
                .isEqualTo("taskrun");
        assertThat(artifact.get("ownerReferences").get(0).get("id").stringValue())
                .isEqualTo("2026-12-22:1");
        assertThat(decoded(artifact)).isEqualTo(text("hi\n"));
    }

    @Test
    void publishSendsThePartialChunkOnceAndCloseSendsNothingMore() throws Exception {
        Store store = new Store();
        OutputChunks chunks = chunks(store);
        chunks.write(text("abc"));
        chunks.publish();
        await(() -> store.created.size() == 1);
        chunks.publish();
        chunks.flush();

        chunks.close();
        assertThat(store.created).hasSize(1);
    }

    @Test
    void publishDoesNotWaitForTheServer() throws Exception {
        Store store = new Store();
        store.gate = new CountDownLatch(1);
        OutputChunks chunks = chunks(store);
        chunks.write(text("abc"));
        chunks.publish();
        chunks.write(text("def"));
        chunks.publish();
        assertThat(store.created).isEmpty();

        store.gate.countDown();
        chunks.close();
        assertThat(store.joined()).isEqualTo(text("abcdef"));
    }

    @Test
    void anEmptyOutputStillGetsOneEmptyChunk() throws Exception {
        Store store = new Store();
        List<String> first = new CopyOnWriteArrayList<>();
        chunks(store, first::add, Duration.ZERO).close();

        assertThat(store.created).hasSize(1);
        assertThat(decoded(store.created.get(0))).isEmpty();
        assertThat(first).hasSize(1);
    }

    @Test
    void aChunkTheServerKeepsFailingIsSkippedAndTheRunGoesOn() throws Exception {
        Store store = new Store();
        store.failing.add(0);
        OutputChunks chunks = chunks(store);
        chunks.write(new byte[CHUNK + 5]);
        chunks.close();

        assertThat(chunks.dropped()).isEqualTo(1);
        assertThat(store.attempts).isEqualTo(OutputChunks.MAX_ATTEMPTS + 1);
        assertThat(store.created).hasSize(1);
        assertThat(store.created.get(0).get("chunk").intValue()).isEqualTo(1);
        assertThat(decoded(store.created.get(0))).hasSize(5);
    }

    @Test
    void anUploadToAnUnreachableServerIsMadeAgainUntilItIsTaken() throws Exception {
        Store store = new Store();
        store.unreachable = 3 * OutputChunks.MAX_ATTEMPTS;
        byte[] output = text("z".repeat(CHUNK + 5));
        OutputChunks chunks = chunks(store);
        chunks.write(output);
        chunks.close();

        assertThat(chunks.dropped()).isZero();
        assertThat(store.created).extracting(a -> a.get("chunk").intValue()).containsExactly(0, 1);
        assertThat(store.joined()).isEqualTo(output);
    }

    @Test
    void aChunkStoredByARequestWithALostResponseIsNotStoredAgain() throws Exception {
        Store store = new Store();
        store.lostResponses = 1;
        List<String> first = new CopyOnWriteArrayList<>();
        OutputChunks chunks = chunks(store, first::add, Duration.ZERO);
        chunks.write(text("abc"));
        chunks.close();

        assertThat(store.created).hasSize(1);
        assertThat(first).containsExactly("2026-12-22:1");
    }

    @Test
    void abandoningEndsTheRetriesAndKeepsTheOutputInTheFile() throws Exception {
        Store store = new Store();
        store.unreachable = Integer.MAX_VALUE;
        OutputChunks chunks = chunks(store, id -> {}, Duration.ofHours(1));
        chunks.write(new byte[2 * CHUNK]);
        await(() -> store.attempts > 0);
        chunks.abandon();
        chunks.close();

        assertThat(chunks.dropped()).isEqualTo(1);
        assertThat(store.created).isEmpty();
        assertThat(dir.resolve("1.log")).hasSize(2 * CHUNK);
    }
}
