package org.taskplan.cli.runner;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.util.Base64;
import java.util.Objects;
import java.util.function.Consumer;
import org.taskplan.client.Json;
import org.taskplan.client.api.ApiClient;
import org.taskplan.client.api.ApiException;
import org.taskplan.client.model.Resource;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * The output of a taskrun, uploaded as {@code artifact} resources while the run goes on (PRD.md, Built-in type: artifact;
 * taskplan-98b.18).
 *
 * <p>Each chunk is at most {@link #CHUNK_BYTES} (the inline cap) and is sent inline, base64-encoded, as a {@code log} artifact
 * with the taskrun and task references, the taskrun as its owner, the label {@code taskrun=<id>} (what {@code taskplan logs -f}
 * watches) and the field {@code chunk} numbering the chunks from 0. A full chunk is sent as soon as it is full. {@link #publish}
 * sends the partial chunk so that a watcher sees the output live; the caller decides how often. {@link #close} sends the rest,
 * and an empty output still gets one empty chunk, so that the taskrun always has an {@code outputRef}. The first chunk's id is
 * handed to {@code onFirst}, which sets the taskrun's {@code outputRef}.
 *
 * <p>The output is also copied to the local file given to the constructor, when there is one. A failed upload is logged and its
 * bytes are dropped; the run goes on, since the command's own result is what matters.
 *
 * <p>Written from the thread that reads the command's output and published from the reconcile thread: the methods are
 * synchronized.
 */
final class OutputChunks extends OutputStream {

    /** The inline cap of an artifact: {@code taskplan.artifact.maxInline}. */
    static final int CHUNK_BYTES = 256 * 1024;

    /** The artifact type of the chunks. */
    static final String ARTIFACT = "artifact";

    private final ApiClient api;
    private final String plan;
    private final String taskrun;
    private final String task;
    private final RunnerLog log;
    private final Consumer<String> onFirst;
    private final OutputStream copy;
    private final ByteArrayOutputStream pending = new ByteArrayOutputStream(CHUNK_BYTES);
    private int next;
    private int dropped;
    private String firstId;
    private boolean closed;

    /**
     * @param plan the plan of the taskrun and of its chunks
     * @param taskrun the taskrun whose output this is
     * @param task the task the run works on
     * @param onFirst told the id of the first chunk stored
     * @param copy a local copy of the output, closed with this stream; null for none
     */
    OutputChunks(
            ApiClient api,
            String plan,
            String taskrun,
            String task,
            RunnerLog log,
            Consumer<String> onFirst,
            OutputStream copy) {
        this.api = Objects.requireNonNull(api, "api");
        this.plan = Objects.requireNonNull(plan, "plan");
        this.taskrun = Objects.requireNonNull(taskrun, "taskrun");
        this.task = Objects.requireNonNull(task, "task");
        this.log = Objects.requireNonNull(log, "log");
        this.onFirst = Objects.requireNonNull(onFirst, "onFirst");
        this.copy = copy;
    }

    @Override
    public synchronized void write(int b) throws IOException {
        if (copy != null) {
            copy.write(b);
        }
        pending.write(b);
        if (pending.size() >= CHUNK_BYTES) {
            sendPending();
        }
    }

    @Override
    public synchronized void write(byte[] bytes, int offset, int length) throws IOException {
        if (copy != null) {
            copy.write(bytes, offset, length);
        }
        int from = offset;
        int end = offset + length;
        while (from < end) {
            int room = CHUNK_BYTES - pending.size();
            int n = Math.min(room, end - from);
            pending.write(bytes, from, n);
            from += n;
            if (pending.size() >= CHUNK_BYTES) {
                sendPending();
            }
        }
    }

    /** Does not send anything: the output is flushed after every write. {@link #publish} sends the partial chunk. */
    @Override
    public void flush() throws IOException {
        if (copy != null) {
            copy.flush();
        }
    }

    /** Sends the bytes received since the last chunk, when there are any. */
    synchronized void publish() {
        if (pending.size() > 0 && !closed) {
            sendPending();
        }
    }

    /** The number of chunks that could not be sent. */
    synchronized int dropped() {
        return dropped;
    }

    @Override
    public synchronized void close() throws IOException {
        if (closed) {
            return;
        }
        closed = true;
        try {
            if (pending.size() > 0 || next == 0) {
                sendPending();
            }
        } finally {
            if (copy != null) {
                copy.close();
            }
        }
    }

    private void sendPending() {
        byte[] bytes = pending.toByteArray();
        pending.reset();
        upload(bytes);
    }

    private void upload(byte[] bytes) {
        int seq = next++;
        ObjectNode body = Json.mapper().createObjectNode();
        body.put("taskrun", taskrun);
        body.put("task", task);
        body.put("kind", "log");
        body.put("chunk", seq);
        body.put("contentType", "text/plain");
        body.put("contentEncoding", "base64");
        body.put("content", Base64.getEncoder().encodeToString(bytes));
        body.putObject("labels").put("taskrun", taskrun);
        ArrayNode owners = body.putArray("ownerReferences");
        owners.addObject().put("type", "taskrun").put("id", taskrun);
        try {
            Resource created = api.create(plan, ARTIFACT, body);
            if (firstId == null) {
                firstId = created.id();
                onFirst.accept(firstId);
            }
        } catch (ApiException | UncheckedIOException e) {
            dropped++;
            log.warn(
                    "artifact.chunk.failed",
                    "taskrun",
                    taskrun,
                    "chunk",
                    seq,
                    "bytes",
                    bytes.length,
                    "status",
                    e instanceof ApiException refusal ? refusal.status() : null,
                    "message",
                    e.getMessage());
        }
    }
}
