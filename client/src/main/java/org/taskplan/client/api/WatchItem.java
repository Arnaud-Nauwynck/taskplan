package org.taskplan.client.api;

import org.taskplan.client.model.Resource;

/** What a watch delivers: a change, a bookmark, or the end of the stream. */
public sealed interface WatchItem {

    /** A change: {@code type} is ADDED, MODIFIED or DELETED; {@code version} is the global revision of the write. */
    record Change(String type, long version, Resource object) implements WatchItem {}

    /** Everything up to {@code version} has been delivered: the resume point moves to it. */
    record Bookmark(long version) implements WatchItem {}

    /** Nothing arrived within the wait of {@link ApiClient.ApiWatch#next}. The watch is still open. */
    record Idle() implements WatchItem {}

    /** The stream ended; {@code reason} says why (end of stream, dropped connection). The caller may resume. */
    record Closed(String reason) implements WatchItem {}
}
