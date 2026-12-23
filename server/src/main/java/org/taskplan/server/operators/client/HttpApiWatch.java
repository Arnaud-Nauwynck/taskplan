package org.taskplan.server.operators.client;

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
import org.taskplan.server.core.ApiException;
import org.taskplan.server.core.Event;
import org.taskplan.server.core.Resource;
import org.taskplan.server.core.ResourceCodec;
import org.taskplan.server.core.ResourceKey;
import org.taskplan.server.watch.WatchItem;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * An open NDJSON watch over HTTP. A virtual reader thread parses the lines into a bounded queue, so {@link #next} can wait
 * with a timeout and {@link #close} can end the stream from any thread.
 *
 * <p>The stream's outcome is delivered in order: the changes and bookmarks, then either a {@link WatchItem.Closed} (end of
 * stream or dropped connection: the caller may resume) or an exception from {@link #next} (an ERROR event: 410 is a
 * {@link org.taskplan.server.core.ApiExceptions.GoneException}, the caller lists again). An idle wait returns a bookmark at
 * the last version delivered, which claims nothing the stream has not sent.
 */
final class HttpApiWatch implements ApiClient.ApiWatch {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final int QUEUE_CAPACITY = 256;

    /** A queued failure: the reader stopped, and {@link #next} rethrows it. */
    private record Failure(RuntimeException error) {}

    private final InputStream body;
    private final BlockingQueue<Object> queue = new ArrayBlockingQueue<>(QUEUE_CAPACITY);
    private final AtomicBoolean closed = new AtomicBoolean();
    private final long sinceVersion;
    private volatile long lastVersion;
    private volatile Thread reader;
    private WatchItem.Closed ended; // set once the stream has ended; only the thread calling next() reads it

    private HttpApiWatch(InputStream body, long sinceVersion) {
        this.body = body;
        this.sinceVersion = sinceVersion;
        this.lastVersion = sinceVersion;
    }

    /** Starts reading {@code body}, the 2xx response body of the watch request made from {@code sinceVersion}. */
    static HttpApiWatch start(InputStream body, long sinceVersion) {
        HttpApiWatch watch = new HttpApiWatch(body, sinceVersion);
        watch.reader = Thread.ofVirtual().name("taskplan-http-watch").start(watch::readLoop);
        return watch;
    }

    @Override
    public WatchItem next(Duration idle) throws InterruptedException {
        if (ended != null) {
            return ended;
        }
        Object next = queue.poll(idle.toNanos(), TimeUnit.NANOSECONDS);
        if (next == null) {
            return new WatchItem.Bookmark(lastVersion);
        }
        if (next instanceof Failure failure) {
            ended = new WatchItem.Closed("failed: " + failure.error().getMessage(), lastVersion);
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
                switch (item) {
                    case WatchItem.Change change -> lastVersion = change.event().version();
                    case WatchItem.Bookmark bookmark -> lastVersion = Math.max(lastVersion, bookmark.revision());
                    case WatchItem.Closed closedItem -> {
                        // not produced by parse
                    }
                }
                queue.put(item);
            }
            if (!closed.get()) {
                queue.put(new WatchItem.Closed("end of stream", lastVersion));
            }
        } catch (IOException e) {
            if (!closed.get()) {
                put(new WatchItem.Closed("connection lost: " + e.getMessage(), lastVersion));
            }
        } catch (ApiException e) {
            put(new Failure(e)); // an ERROR event: GoneException for 410, the matching ApiException otherwise
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt(); // close() was called: nobody waits for the items any more
        } catch (RuntimeException e) {
            put(new Failure(new IllegalStateException("malformed watch event: " + e.getMessage(), e)));
        }
    }

    /** Parses one NDJSON line into a change or a bookmark; an ERROR event throws its exception. */
    static WatchItem parse(String line) {
        JsonNode node = JSON.readTree(line);
        String event = node.path("event").stringValue();
        if (event == null) {
            throw new IllegalArgumentException("watch event without an event member: " + line);
        }
        return switch (event) {
            case "ADDED", "MODIFIED", "DELETED" -> {
                Resource object =
                        ResourceCodec.fromJson(node.path("object").toString().getBytes(StandardCharsets.UTF_8));
                yield new WatchItem.Change(new Event(
                        Event.EventType.valueOf(event),
                        ResourceKey.of(object),
                        node.path("version").longValue(),
                        object));
            }
            case "BOOKMARK" -> new WatchItem.Bookmark(node.path("version").longValue());
            case "ERROR" -> throw errorOf(node.path("error"));
            default -> throw new IllegalArgumentException("unknown watch event " + event);
        };
    }

    private static RuntimeException errorOf(JsonNode error) {
        int status = error.path("status").intValue();
        String detail = error.path("detail").stringValue();
        return HttpApiClient.refusal(
                status == 0 ? 500 : status,
                JSON.createObjectNode()
                        .put("detail", detail == null ? "watch error" : "watch error: " + detail)
                        .put("code", error.path("code").stringValue())
                        .toString());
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
