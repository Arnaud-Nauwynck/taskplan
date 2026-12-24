package org.taskplan.server.core;

import java.util.Map;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * A change event: exactly one per committed write, ordered by {@code version} (the global revision of the write).
 *
 * <p>A MODIFIED event also keeps what the write changed, so that a watch can tell whether the object matched its selectors
 * before the change without reading state. Neither part is sent to watch clients.
 *
 * @param type ADDED, MODIFIED or DELETED
 * @param key the resource written
 * @param version global revision of the write
 * @param object the full document after the change; the last state for DELETED
 * @param previousLabels the labels before the change, set on MODIFIED events; {@code null} when unknown or not a
 *     modification
 * @param previousFields the top-level fields other than {@code labels} that the write changed, with their value before it
 *     (JSON null for a field that was absent), set on MODIFIED events; {@code null} when unknown (an event recorded before
 *     this was tracked) or not a modification. Read-only: the node is shared, not copied.
 */
public record Event(
        EventType type,
        ResourceKey key,
        long version,
        Resource object,
        Map<String, String> previousLabels,
        ObjectNode previousFields) {

    /** Kind of change. */
    public enum EventType {
        ADDED,
        MODIFIED,
        DELETED
    }

    public Event {
        previousLabels = previousLabels == null ? null : Map.copyOf(previousLabels);
    }

    /** An event without the state before the change. */
    public Event(EventType type, ResourceKey key, long version, Resource object) {
        this(type, key, version, object, null, null);
    }

    /** The MODIFIED event of a write that replaced {@code before} by {@code after}, at the version of {@code after}. */
    public static Event modified(Resource before, Resource after) {
        return new Event(
                EventType.MODIFIED,
                ResourceKey.of(after),
                after.version(),
                after,
                before.labels(),
                changedFields(ResourceCodec.toNode(before), ResourceCodec.toNode(after)));
    }

    /**
     * The object before the change, rebuilt from the object and what the write changed.
     *
     * @throws IllegalStateException when the event does not carry the state before the change
     */
    public Resource previous() {
        if (previousLabels == null || previousFields == null) {
            throw new IllegalStateException("event " + version + " has no previous state");
        }
        ObjectNode document = ResourceCodec.toNode(object);
        for (Map.Entry<String, JsonNode> field : previousFields.properties()) {
            if (field.getValue().isNull()) {
                document.remove(field.getKey());
            } else {
                document.set(field.getKey(), field.getValue());
            }
        }
        ObjectNode labels = document.putObject("labels");
        previousLabels.forEach(labels::put);
        return ResourceCodec.fromNode(document);
    }

    private static ObjectNode changedFields(ObjectNode before, ObjectNode after) {
        ObjectNode changed = before.objectNode();
        for (Map.Entry<String, JsonNode> field : before.properties()) {
            if (!field.getValue().equals(after.get(field.getKey()))) {
                changed.set(field.getKey(), field.getValue());
            }
        }
        for (String name : after.propertyNames()) {
            if (!before.has(name)) {
                changed.putNull(name);
            }
        }
        changed.remove("labels");
        return changed;
    }
}
