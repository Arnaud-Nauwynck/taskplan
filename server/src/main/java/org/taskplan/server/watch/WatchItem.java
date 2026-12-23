package org.taskplan.server.watch;

import org.taskplan.server.core.Event;

/** What a watch delivers: a matching change, a bookmark, or the end of the stream. */
public sealed interface WatchItem permits WatchItem.Change, WatchItem.Bookmark, WatchItem.Closed {

    /** A committed change that matches the watch's filter. */
    record Change(Event event) implements WatchItem {}

    /**
     * Nothing matching happened up to {@code revision}: a client may resume from it without relisting. Sent when the
     * stream is idle.
     */
    record Bookmark(long revision) implements WatchItem {}

    /**
     * The stream ended. The client resumes from {@code resumeFrom}, the last revision it was given. A slow consumer gets
     * this when its buffer overflowed; a closed subscription gets it on the next read.
     */
    record Closed(String reason, long resumeFrom) implements WatchItem {}
}
