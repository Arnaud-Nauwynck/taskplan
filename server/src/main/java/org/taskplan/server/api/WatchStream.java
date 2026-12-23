package org.taskplan.server.api;

import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import org.springframework.http.HttpHeaders;
import org.springframework.http.InvalidMediaTypeException;
import org.springframework.http.MediaType;
import org.taskplan.server.core.ApiException;
import org.taskplan.server.core.ApiExceptions.GoneException;
import org.taskplan.server.core.ApiExceptions.InvalidException;
import org.taskplan.server.core.Event;
import org.taskplan.server.core.ResourceCodec;
import org.taskplan.server.core.SecretFields;
import org.taskplan.server.watch.WatchHub;
import org.taskplan.server.watch.WatchItem;
import org.taskplan.server.watch.WatchSubscription;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * Writes one watch to an HTTP response, blocking the calling (virtual) thread until the stream ends.
 *
 * <p>Events are JSON objects:
 * <ul>
 *   <li>{@code {"event":"ADDED|MODIFIED|DELETED","version":N,"object":{...}}}: a change; {@code version} is its global
 *       revision, {@code object} the resource after it (the last state for a delete).
 *   <li>{@code {"event":"BOOKMARK","version":N}}: everything up to {@code N} was delivered; resume from it.
 *   <li>{@code {"event":"ERROR","error":{"code":...,"status":...,"title":...,"detail":...}}}: the client cannot resume
 *       and must list again. The stream ends after it.
 * </ul>
 *
 * <p>A stream that ends without an ERROR (timeout, slow consumer, shutdown) is resumed from the last version received.
 */
final class WatchStream {

    /** Wire format of a watch. */
    enum Format {
        /** One JSON event per line. */
        NDJSON(MediaType.APPLICATION_NDJSON),
        /** Server-sent events: {@code id} is the revision, {@code event} the event name, {@code data} the JSON event. */
        SSE(MediaType.TEXT_EVENT_STREAM);

        private final MediaType mediaType;

        Format(MediaType mediaType) {
            this.mediaType = mediaType;
        }

        /** The format an {@code Accept} header asks for: the first of the two it names, NDJSON when it names neither. */
        static Format fromAccept(String accept) {
            List<MediaType> accepted;
            try {
                accepted = MediaType.parseMediaTypes(accept);
            } catch (InvalidMediaTypeException e) {
                throw new InvalidException("invalid Accept header: " + e.getMessage());
            }
            for (MediaType candidate : accepted) {
                for (Format format : values()) {
                    if (candidate.equalsTypeAndSubtype(format.mediaType)) {
                        return format;
                    }
                }
            }
            return NDJSON;
        }
    }

    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    private final WatchHub hub;
    private final Duration heartbeat;

    WatchStream(WatchHub hub, Duration heartbeat) {
        this.hub = hub;
        this.heartbeat = heartbeat;
    }

    /**
     * Streams {@code subscription} until the timeout, the end of the subscription, or the client going away; closes it in
     * every case.
     *
     * @param from revision the watch starts after, announced in a bookmark after the initial events
     * @param initial the ADDED events of the initial state (sendInitialEvents), sent before that bookmark; empty otherwise
     */
    void run(
            WatchSubscription subscription,
            long from,
            List<Event> initial,
            Format format,
            Duration timeout,
            HttpServletResponse response) {
        try (subscription) {
            response.setStatus(HttpServletResponse.SC_OK);
            response.setContentType(format.mediaType.toString());
            response.setHeader(HttpHeaders.CACHE_CONTROL, "no-cache");
            response.setHeader("X-Accel-Buffering", "no"); // nginx would hold events back
            OutputStream out = response.getOutputStream();
            // Sends the headers at once. The bookmark gives a client without a starting revision one to resume from,
            // and
            // follows the initial events, so resuming from it never skips one.
            for (Event event : initial) {
                write(out, change(format, event));
            }
            write(out, bookmark(format, from));
            pump(subscription, from, format, timeout, out);
        } catch (IOException e) {
            // The client went away; there is nobody to report to.
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private void pump(WatchSubscription subscription, long from, Format format, Duration timeout, OutputStream out)
            throws IOException, InterruptedException {
        long deadline = System.nanoTime() + timeout.toNanos();
        long bookmarked = from;
        while (true) {
            Duration left = Duration.ofNanos(deadline - System.nanoTime());
            if (!left.isPositive()) {
                return;
            }
            switch (subscription.next(left.compareTo(heartbeat) < 0 ? left : heartbeat)) {
                case WatchItem.Change change -> write(out, change(format, change.event()));
                case WatchItem.Bookmark bookmark -> {
                    // SSE has comments for a pure keep-alive; NDJSON repeats the bookmark.
                    boolean news = bookmark.revision() != bookmarked;
                    write(
                            out,
                            news || format == Format.NDJSON
                                    ? bookmark(format, bookmark.revision())
                                    : ": heartbeat\n\n");
                    bookmarked = bookmark.revision();
                }
                case WatchItem.Closed closed -> {
                    try {
                        hub.requireResumable(closed.resumeFrom());
                    } catch (GoneException gone) {
                        write(out, error(format, gone));
                    }
                    return;
                }
            }
        }
    }

    private static String change(Format format, Event event) {
        String json = "{\"event\":\"" + event.type() + "\",\"version\":" + event.version() + ",\"object\":"
                + ResourceCodec.toJson(SecretFields.redact(event.object())) + "}";
        return frame(format, event.type().name(), event.version(), json);
    }

    private static String bookmark(Format format, long revision) {
        return frame(format, "BOOKMARK", revision, "{\"event\":\"BOOKMARK\",\"version\":" + revision + "}");
    }

    private static String error(Format format, ApiException error) {
        ObjectNode json = MAPPER.createObjectNode().put("event", "ERROR");
        json.putObject("error")
                .put("code", error.code().code())
                .put("status", error.status())
                .put("title", error.code().title())
                .put("detail", error.getMessage());
        return frame(format, "ERROR", null, json.toString());
    }

    /** One event in the wire format. The JSON is compact, so it never holds a raw line break. */
    private static String frame(Format format, String name, Long id, String json) {
        return switch (format) {
            case NDJSON -> json + "\n";
            case SSE -> (id == null ? "" : "id: " + id + "\n") + "event: " + name + "\ndata: " + json + "\n\n";
        };
    }

    private static void write(OutputStream out, String text) throws IOException {
        out.write(text.getBytes(StandardCharsets.UTF_8));
        out.flush();
    }
}
