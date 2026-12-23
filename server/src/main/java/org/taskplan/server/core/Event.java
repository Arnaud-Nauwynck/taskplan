package org.taskplan.server.core;

import java.util.Map;

/**
 * A change event: exactly one per committed write, ordered by {@code version} (the global revision of the write).
 *
 * @param type ADDED, MODIFIED or DELETED
 * @param key the resource written
 * @param version global revision of the write
 * @param object the full document after the change; the last state for DELETED
 * @param previousLabels the labels before the change, set on MODIFIED events (a watch with a label selector needs them
 *     to see a transition out of the selector); {@code null} when unknown or not a modification
 */
public record Event(
        EventType type, ResourceKey key, long version, Resource object, Map<String, String> previousLabels) {

    /** Kind of change. */
    public enum EventType {
        ADDED,
        MODIFIED,
        DELETED
    }

    public Event {
        previousLabels = previousLabels == null ? null : Map.copyOf(previousLabels);
    }

    /** An event without the labels before the change. */
    public Event(EventType type, ResourceKey key, long version, Resource object) {
        this(type, key, version, object, null);
    }
}
