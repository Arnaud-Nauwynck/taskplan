package org.taskplan.server.core;

/**
 * A change event: exactly one per committed write, ordered by {@code version} (the global revision of the write).
 *
 * @param type ADDED, MODIFIED or DELETED
 * @param key the resource written
 * @param version global revision of the write
 * @param object the full document after the change; the last state for DELETED
 */
public record Event(EventType type, ResourceKey key, long version, Resource object) {

    /** Kind of change. */
    public enum EventType {
        ADDED,
        MODIFIED,
        DELETED
    }
}
