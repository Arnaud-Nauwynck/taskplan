package org.taskplan.cli.runner;

import java.io.IOException;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Objects;
import java.util.function.Consumer;
import org.taskplan.client.Json;
import org.taskplan.client.api.ApiClient;
import org.taskplan.client.api.ApiClient.ListOptions;
import org.taskplan.client.api.ApiException;
import org.taskplan.client.api.ListPage;
import org.taskplan.client.model.Resource;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * The output of a taskrun, uploaded as {@code artifact} resources while the run goes on (PRD.md, Built-in type: artifact;
 * taskplan-98b.18).
 *
 * <p>Each chunk is at most {@link #CHUNK_BYTES}. A chunk of at most {@link #INLINE_BYTES} is sent inline, base64-encoded; a
 * larger one is uploaded first and named by {@code contentRef}, so that the server keeps it out of its resource log. A server
 * that takes no uploads gets such a chunk as inline pieces of at most {@link #MAX_INLINE_BYTES}, each a chunk of its own. A
 * chunk is a {@code log} artifact with the taskrun and task references, the taskrun as its owner, the label {@code taskrun=<id>} (what {@code taskplan logs -f}
 * watches) and the field {@code chunk} numbering the chunks from 0. A full chunk is sent as soon as it is full. {@link #publish}
 * sends the partial chunk so that a watcher sees the output live; the caller decides how often. {@link #close} sends the rest,
 * and an empty output still gets one empty chunk, so that the taskrun always has an {@code outputRef}. The first chunk's id is
 * handed to {@code onFirst}, which sets the taskrun's {@code outputRef}.
 *
 * <p>The output is written to the local file given to the constructor, and uploaded from that file by a thread of its own, in
 * order: neither the command nor the caller of {@link #publish} waits for the server. An upload that the server could not
 * take is made again: without limit while the server is out of reach, {@link #MAX_ATTEMPTS} times after another server
 * error. A refused chunk is logged and skipped. {@link #close} waits at most {@link #DRAIN_TIMEOUT} for the uploads; what
 * is left then, or after {@link #abandon}, stays in the local file only.
 */
final class OutputChunks extends OutputStream {

    /** The size of a full chunk. */
    static final int CHUNK_BYTES = 1024 * 1024;

    /** The largest chunk sent inline: what a slow trickle of output publishes is not worth an upload. */
    static final int INLINE_BYTES = 4096;

    /** The inline cap of an artifact: {@code taskplan.artifact.maxInline}. */
    static final int MAX_INLINE_BYTES = 256 * 1024;

    /** The artifact type of the chunks. */
    static final String ARTIFACT = "artifact";

    /** The attempts made to send a chunk to a server that answers with an error other than being unavailable. */
    static final int MAX_ATTEMPTS = 5;

    /** How long {@link #close} and {@link #awaitDrained} wait for the uploads once the output has ended. */
    private static final Duration DRAIN_TIMEOUT = Duration.ofMinutes(2);

    /** The pause before the second attempt; it doubles up to ten times as long. */
    private static final Duration RETRY_DELAY = Duration.ofSeconds(1);

    /** A chunk retried that long is logged again every this many attempts. */
    private static final int RETRY_LOG_EVERY = 30;

    /** How long an upload in progress is waited for once the uploads are given up. */
    private static final Duration ABANDON_WAIT = Duration.ofSeconds(5);

    private final ApiClient api;
    private final String plan;
    private final String taskrun;
    private final String task;
    private final RunnerLog log;
    private final Consumer<String> onFirst;
    private final Path file;
    private final Duration retryDelay;
    private final Thread uploader;

    /** The local copy. Its position is shared, so it is used under the lock only. */
    private final RandomAccessFile copy;

    // Guarded by this.
    private long written;
    private long publishUpTo;
    private long sent;
    private boolean finished;
    private boolean abandoned;
    private boolean closed;

    // Written by the upload thread only.
    private volatile int next;
    private volatile int dropped;
    private String firstId;

    /**
     * @param plan the plan of the taskrun and of its chunks
     * @param taskrun the taskrun whose output this is
     * @param task the task the run works on
     * @param onFirst told the id of the first chunk stored, on the upload thread
     * @param file the local copy of the output, replaced when it exists
     */
    OutputChunks(
            ApiClient api, String plan, String taskrun, String task, RunnerLog log, Consumer<String> onFirst, Path file)
            throws IOException {
        this(api, plan, taskrun, task, log, onFirst, file, RETRY_DELAY);
    }

    OutputChunks(
            ApiClient api,
            String plan,
            String taskrun,
            String task,
            RunnerLog log,
            Consumer<String> onFirst,
            Path file,
            Duration retryDelay)
            throws IOException {
        this.api = Objects.requireNonNull(api, "api");
        this.plan = Objects.requireNonNull(plan, "plan");
        this.taskrun = Objects.requireNonNull(taskrun, "taskrun");
        this.task = Objects.requireNonNull(task, "task");
        this.log = Objects.requireNonNull(log, "log");
        this.onFirst = Objects.requireNonNull(onFirst, "onFirst");
        this.file = Objects.requireNonNull(file, "file");
        this.retryDelay = Objects.requireNonNull(retryDelay, "retryDelay");
        // Held open: the chunks are read back even when the file is deleted meanwhile.
        this.copy = new RandomAccessFile(file.toFile(), "rw");
        copy.setLength(0);
        this.uploader = Thread.ofVirtual().name("run-output").start(this::uploadAll);
    }

    @Override
    public void write(int b) throws IOException {
        write(new byte[] {(byte) b}, 0, 1);
    }

    @Override
    public synchronized void write(byte[] bytes, int offset, int length) throws IOException {
        if (finished) {
            throw new IOException("the output has ended");
        }
        copy.seek(written);
        copy.write(bytes, offset, length);
        written += length;
        notifyAll();
    }

    /** Has the bytes received since the last chunk sent, without waiting for it. */
    synchronized void publish() {
        publishUpTo = written;
        notifyAll();
    }

    /** Stops retrying: what is left is sent once, and given up at the first failure. */
    synchronized void abandon() {
        abandoned = true;
        notifyAll();
    }

    /**
     * Ends the output and waits for the uploads, at most {@link #DRAIN_TIMEOUT}; then, or when interrupted, they are given
     * up.
     */
    void awaitDrained() {
        synchronized (this) {
            finished = true;
            notifyAll();
        }
        try {
            if (!uploader.join(DRAIN_TIMEOUT)) {
                abandon();
                uploader.join(ABANDON_WAIT);
            }
        } catch (InterruptedException e) {
            abandon();
            Thread.currentThread().interrupt();
        }
    }

    /** The number of chunks that could not be sent. */
    int dropped() {
        return dropped;
    }

    @Override
    public void close() throws IOException {
        synchronized (this) {
            if (closed) {
                return;
            }
            closed = true;
        }
        awaitDrained();
        synchronized (this) {
            // An upload still under way finds the file closed and stops.
            abandoned = true;
            copy.close();
        }
    }

    /** The bytes of the next chunk, once there is one to send; null when all of the output has been taken. */
    private synchronized byte[] nextChunk() throws IOException, InterruptedException {
        while (true) {
            long end;
            if (written - sent >= CHUNK_BYTES) {
                end = sent + CHUNK_BYTES;
            } else if (finished) {
                if (written == sent && next > 0) {
                    return null;
                }
                end = written;
            } else if (publishUpTo > sent) {
                end = publishUpTo;
            } else {
                wait();
                continue;
            }
            byte[] bytes = new byte[(int) (end - sent)];
            copy.seek(sent);
            copy.readFully(bytes);
            sent = end;
            return bytes;
        }
    }

    private void uploadAll() {
        try {
            byte[] bytes = nextChunk();
            while (bytes != null && upload(bytes)) {
                bytes = nextChunk();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (IOException | RuntimeException e) {
            log.warn("artifact.upload.stopped", "taskrun", taskrun, "file", file.toString(), "message", e.toString());
        }
    }

    /** @return whether to go on with the chunks that follow */
    private boolean upload(byte[] bytes) throws InterruptedException {
        try {
            return send(bytes, bytes.length <= INLINE_BYTES);
        } catch (UnsupportedOperationException e) {
            for (int from = 0; from < bytes.length; from += MAX_INLINE_BYTES) {
                byte[] piece = Arrays.copyOfRange(bytes, from, Math.min(from + MAX_INLINE_BYTES, bytes.length));
                if (!send(piece, true)) {
                    return false;
                }
            }
            return true;
        }
    }

    /**
     * Stores one chunk, uploading its bytes first unless they are sent inline.
     *
     * @return whether to go on with the chunks that follow
     * @throws UnsupportedOperationException when the server takes no uploads and the chunk is not sent inline
     */
    private boolean send(byte[] bytes, boolean inline) throws InterruptedException {
        int seq = next;
        boolean createTried = false;
        for (int attempt = 1; ; attempt++) {
            try {
                // A lost response hides that the chunk was stored: it must not be stored twice.
                Resource stored = createTried ? stored(seq) : null;
                if (stored == null) {
                    String contentRef = inline ? null : api.upload(plan, bytes);
                    createTried = true;
                    stored = create(seq, bytes, contentRef);
                }
                next = seq + 1;
                if (firstId == null) {
                    firstId = stored.id();
                    onFirst.accept(firstId);
                }
                return true;
            } catch (ApiException | UncheckedIOException e) {
                int status = e instanceof ApiException refusal ? refusal.status() : 0;
                boolean unavailable = status == 0 || List.of(429, 502, 503, 504).contains(status);
                boolean retryable = unavailable || status == 408 || status >= 500;
                boolean givenUp;
                synchronized (this) {
                    givenUp = retryable && abandoned;
                }
                if (givenUp || !retryable || (!unavailable && attempt >= MAX_ATTEMPTS)) {
                    next = seq + 1;
                    failed(seq, bytes.length, status, e);
                    // A server given up on is not asked for the chunks that follow.
                    return !givenUp;
                }
                if (attempt % RETRY_LOG_EVERY == 1) {
                    log.warn("artifact.chunk.retried", "taskrun", taskrun, "chunk", seq, "message", e.getMessage());
                }
                pause(attempt);
            }
        }
    }

    private synchronized void pause(int attempt) throws InterruptedException {
        long millis = retryDelay.toMillis() * Math.min(10, 1L << Math.min(attempt - 1, 4));
        long end = System.nanoTime() + Duration.ofMillis(millis).toNanos();
        // Writes wake it too; only abandoning ends the pause early.
        for (long left = millis; left > 0 && !abandoned; left = (end - System.nanoTime()) / 1_000_000) {
            wait(left);
        }
    }

    /** The chunk of this number that the server has already, or null. */
    private Resource stored(int seq) {
        ListOptions options = ListOptions.subtreeOf(plan, ARTIFACT, "taskrun=" + taskrun, null);
        String token = null;
        do {
            ListPage page = api.list(token == null ? options : options.withContinue(token));
            for (Resource artifact : page.items()) {
                if (taskrun.equals(artifact.additionalProperties().get("taskrun"))
                        && "log".equals(artifact.additionalProperties().get("kind"))
                        && artifact.additionalProperties().get("chunk") instanceof Number chunk
                        && chunk.intValue() == seq) {
                    return artifact;
                }
            }
            token = page.continueToken();
        } while (token != null);
        return null;
    }

    /** Creates the artifact of one chunk, naming the uploaded {@code contentRef} or else carrying the bytes. */
    private Resource create(int seq, byte[] bytes, String contentRef) {
        ObjectNode body = Json.mapper().createObjectNode();
        body.put("taskrun", taskrun);
        body.put("task", task);
        body.put("kind", "log");
        body.put("chunk", seq);
        body.put("contentType", "text/plain");
        if (contentRef == null) {
            body.put("contentEncoding", "base64");
            body.put("content", Base64.getEncoder().encodeToString(bytes));
        } else {
            body.put("contentRef", contentRef);
        }
        body.putObject("labels").put("taskrun", taskrun);
        ArrayNode owners = body.putArray("ownerReferences");
        owners.addObject().put("type", "taskrun").put("id", taskrun);
        return api.create(plan, ARTIFACT, body);
    }

    private void failed(int seq, int bytes, int status, RuntimeException e) {
        dropped++;
        log.warn(
                "artifact.chunk.failed",
                "taskrun",
                taskrun,
                "chunk",
                seq,
                "bytes",
                bytes,
                "status",
                status == 0 ? null : status,
                "file",
                file.toString(),
                "message",
                e.getMessage());
    }
}
