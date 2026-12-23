package org.taskplan.client.http;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.taskplan.client.Json;
import org.taskplan.client.api.ApiClient.ApiWatch;
import org.taskplan.client.api.ApiException;
import org.taskplan.client.api.GoneException;
import org.taskplan.client.api.WatchItem;
import org.taskplan.client.model.Resource;
import tools.jackson.databind.JsonNode;

/**
 * An open NDJSON watch. A virtual reader thread parses the lines into a bounded queue, so the caller's {@link #next} can wait
 * with a timeout and {@link #close} can end the stream from any thread.
 *
 * <p>The stream's outcome is delivered in order: the changes and bookmarks, then either a {@link WatchItem.Closed} (end of
 * stream or dropped connection: the caller may resume) or an exception from {@link #next} (an ERROR event: 410 is a
 * {@link GoneException}, the caller lists again).
 */
final class HttpApiWatch implements ApiWatch {

    private static final int QUEUE_CAPACITY = 256;

    /** A queued failure: the reader stopped, and {@link #next} rethrows it. */
    private record Failure(RuntimeException error) {}

    private final InputStream body;
    private final BlockingQueue<Object> queue = new ArrayBlockingQueue<>(QUEUE_CAPACITY);
    private final AtomicBoolean closed = new AtomicBoolean();
    private volatile Thread reader;
    private WatchItem.Closed ended; // set once the stream has ended; only the thread calling next() reads it

    private HttpApiWatch(InputStream body) {
        this.body = body;
    }

    /** Starts reading {@code body}, the 2xx response body of the watch request. */
    static HttpApiWatch start(InputStream body) {
        HttpApiWatch watch = new HttpApiWatch(body);
        watch.reader = Thread.ofVirtual().name("taskplan-watch").start(watch::readLoop);
        return watch;
    }

    @Override
    public WatchItem next(Duration idle) throws InterruptedException {
        if (ended != null) {
            return ended;
        }
        Object next = queue.poll(idle.toNanos(), TimeUnit.NANOSECONDS);
        if (next == null) {
            return new WatchItem.Idle();
        }
        if (next instanceof Failure failure) {
            ended = new WatchItem.Closed("failed: " + failure.error().getMessage());
            throw failure.error();
        }
        WatchItem item = (WatchItem) next;
        if (item instanceof WatchItem.Closed closedItem) {
            ended = closedItem;
        }
        return item;
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        Thread current = reader;
        if (current != null) {
            current.interrupt();
        }
        try {
            body.close(); // cancels the JDK exchange, which unblocks a read in progress
        } catch (IOException e) {
            // the stream is already broken: nothing left to release
        }
        if (current != null && current != Thread.currentThread()) {
            try {
                current.join(TimeUnit.SECONDS.toMillis(5));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private void readLoop() {
        try (BufferedReader lines = new BufferedReader(new InputStreamReader(body, StandardCharsets.UTF_8))) {
            String line;
            while (!closed.get() && (line = lines.readLine()) != null) {
                if (line.isBlank()) {
                    continue;
                }
                WatchItem item = parse(line);
                queue.put(item);
                if (item instanceof WatchItem.Closed) {
                    return;
                }
            }
            if (!closed.get()) {
                queue.put(new WatchItem.Closed("end of stream"));
            }
        } catch (IOException e) {
            if (!closed.get()) {
                put(new WatchItem.Closed("connection lost: " + e.getMessage()));
            }
        } catch (ApiException e) {
            put(new Failure(e)); // an ERROR event: GoneException for 410, ApiException otherwise
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt(); // close() was called: nobody waits for the items any more
        } catch (RuntimeException e) {
            put(new Failure(new IllegalStateException("malformed watch event: " + e.getMessage(), e)));
        }
    }

    /** Parses one NDJSON line into a change, a bookmark, or an error. */
    static WatchItem parse(String line) {
        JsonNode node = Json.mapper().readTree(line);
        String event = Json.text(node.path("event"));
        if (event == null) {
            throw new IllegalArgumentException("watch event without an event member: " + line);
        }
        return switch (event) {
            case "ADDED", "MODIFIED", "DELETED" -> {
                Resource object = Json.mapper().treeToValue(node.path("object"), Resource.class);
                yield new WatchItem.Change(event, node.path("version").longValue(), object);
            }
            case "BOOKMARK" -> new WatchItem.Bookmark(node.path("version").longValue());
            case "ERROR" -> throw errorOf(node, line);
            default -> throw new IllegalArgumentException("unknown watch event " + event);
        };
    }

    private static ApiException errorOf(JsonNode node, String line) {
        JsonNode error = node.path("error");
        int status = error.path("status").intValue();
        String code = Json.text(error.path("code"));
        if (status == 0 && "gone".equals(code)) {
            status = 410;
        }
        String detail = Json.text(error.path("detail"));
        String message = "watch error " + code + (detail == null ? "" : ": " + detail);
        return status == 410 ? new GoneException(message, line) : new ApiException(status, message, line);
    }

    /** Queues a terminal item from the reader thread; gives up quietly when the watch was closed meanwhile. */
    private void put(Object item) {
        try {
            queue.put(item);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
