package org.taskplan.cli.runner;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.taskplan.client.api.ApiClient;
import org.taskplan.client.api.ApiException;
import org.taskplan.client.api.ListPage;
import org.taskplan.client.model.Resource;
import tools.jackson.databind.node.ObjectNode;

class OutputChunksTest {

    private static final int CHUNK = OutputChunks.CHUNK_BYTES;

    /** Records the artifacts created; fails the creates whose chunk number is in {@code failing}. */
    private static final class Store implements ApiClient {
        final List<ObjectNode> created = new ArrayList<>();
        final List<Integer> failing = new ArrayList<>();

        @Override
        public Resource get(String plan, String type, String id) {
            throw new UnsupportedOperationException();
        }

        @Override
        public ListPage list(ListOptions options) {
            throw new UnsupportedOperationException();
        }

        @Override
        public Resource create(String plan, String type, ObjectNode body) {
            int chunk = body.get("chunk").intValue();
            if (failing.contains(chunk)) {
                throw new ApiException(500, "boom", "");
            }
            created.add(body);
            return new Resource(
                    type,
                    plan,
                    "2026-12-22:" + created.size(),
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
                    Map.of());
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

    private static RunnerLog log() {
        return new RunnerLog(
                new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8), Clock.systemUTC());
    }

    private static byte[] decoded(ObjectNode artifact) {
        return Base64.getDecoder().decode(artifact.get("content").stringValue());
    }

    @Test
    void fullChunksGoUpAsTheOutputComesAndTheRestAtClose() throws Exception {
        Store store = new Store();
        List<String> first = new ArrayList<>();
        byte[] output = "x".repeat(600 * 1024).getBytes(StandardCharsets.UTF_8);
        try (OutputChunks chunks =
                new OutputChunks(store, "p", "2026-12-22:1", "2026-12-22:2", log(), first::add, null)) {
            chunks.write(output, 0, 100 * 1024);
            assertThat(store.created).isEmpty();
            chunks.write(output, 100 * 1024, output.length - 100 * 1024);
            assertThat(store.created).hasSize(2);
        }

        assertThat(store.created).hasSize(3);
        assertThat(store.created.get(0).get("chunk").intValue()).isZero();
        assertThat(store.created.get(2).get("chunk").intValue()).isEqualTo(2);
        assertThat(decoded(store.created.get(0))).hasSize(CHUNK);
        assertThat(decoded(store.created.get(2))).hasSize(600 * 1024 - 2 * CHUNK);
        ByteArrayOutputStream joined = new ByteArrayOutputStream();
        store.created.forEach(a -> joined.writeBytes(decoded(a)));
        assertThat(joined.toByteArray()).isEqualTo(output);
        assertThat(first).containsExactly("2026-12-22:1");
    }

    @Test
    void theArtifactsCarryTheRunAsLabelOwnerAndReferences() throws Exception {
        Store store = new Store();
        try (OutputChunks chunks =
                new OutputChunks(store, "p", "2026-12-22:7", "2026-12-22:3", log(), id -> {}, null)) {
            chunks.write("hi\n".getBytes(StandardCharsets.UTF_8));
        }

        ObjectNode artifact = store.created.get(0);
        assertThat(artifact.get("taskrun").stringValue()).isEqualTo("2026-12-22:7");
        assertThat(artifact.get("task").stringValue()).isEqualTo("2026-12-22:3");
        assertThat(artifact.get("kind").stringValue()).isEqualTo("log");
        assertThat(artifact.get("contentEncoding").stringValue()).isEqualTo("base64");
        assertThat(artifact.get("labels").get("taskrun").stringValue()).isEqualTo("2026-12-22:7");
        assertThat(artifact.get("ownerReferences").get(0).get("type").stringValue())
                .isEqualTo("taskrun");
        assertThat(artifact.get("ownerReferences").get(0).get("id").stringValue())
                .isEqualTo("2026-12-22:7");
        assertThat(decoded(artifact)).isEqualTo("hi\n".getBytes(StandardCharsets.UTF_8));
    }

    @Test
    void publishSendsThePartialChunkOnceAndCloseSendsNothingMore() throws Exception {
        Store store = new Store();
        OutputChunks chunks = new OutputChunks(store, "p", "2026-12-22:1", "2026-12-22:2", log(), id -> {}, null);
        chunks.write("abc".getBytes(StandardCharsets.UTF_8));
        chunks.publish();
        chunks.publish();
        chunks.flush();
        assertThat(store.created).hasSize(1);

        chunks.close();
        assertThat(store.created).hasSize(1);
    }

    @Test
    void anEmptyOutputStillGetsOneEmptyChunk() throws Exception {
        Store store = new Store();
        List<String> first = new ArrayList<>();
        new OutputChunks(store, "p", "2026-12-22:1", "2026-12-22:2", log(), first::add, null).close();

        assertThat(store.created).hasSize(1);
        assertThat(decoded(store.created.get(0))).isEmpty();
        assertThat(first).hasSize(1);
    }

    @Test
    void aFailedUploadIsDroppedAndTheRunGoesOn() throws Exception {
        Store store = new Store();
        store.failing.add(0);
        OutputChunks chunks = new OutputChunks(store, "p", "2026-12-22:1", "2026-12-22:2", log(), id -> {}, null);
        chunks.write(new byte[CHUNK + 5]);
        chunks.close();

        assertThat(chunks.dropped()).isEqualTo(1);
        assertThat(store.created).hasSize(1);
        assertThat(store.created.get(0).get("chunk").intValue()).isEqualTo(1);
        assertThat(decoded(store.created.get(0))).hasSize(5);
    }

    @Test
    void theLocalCopyHasTheWholeOutput() throws Exception {
        Store store = new Store();
        ByteArrayOutputStream copy = new ByteArrayOutputStream();
        try (OutputChunks chunks =
                new OutputChunks(store, "p", "2026-12-22:1", "2026-12-22:2", log(), id -> {}, copy)) {
            chunks.write(new byte[CHUNK + 1]);
        }
        assertThat(copy.toByteArray()).hasSize(CHUNK + 1);
    }
}
