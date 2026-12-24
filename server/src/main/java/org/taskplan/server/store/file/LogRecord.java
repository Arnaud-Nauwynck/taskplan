package org.taskplan.server.store.file;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.taskplan.server.core.Event;
import org.taskplan.server.core.Event.EventType;
import org.taskplan.server.core.Resource;
import org.taskplan.server.core.ResourceCodec;
import org.taskplan.server.core.ResourceKey;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/** One line of the event log, and its JSON encoding. */
sealed interface LogRecord {

    /** One atomic batch of writes. */
    record Batch(List<Event> events) implements LogRecord {}

    /** The day-id counter after an id was issued. */
    record Counter(String day, long n) implements LogRecord {}

    /** Events at or below {@code upTo} were dropped from the watch history. */
    record Compact(long upTo) implements LogRecord {}

    /** The record as a newline-terminated JSON line. */
    default byte[] encode() {
        JsonMapper json = Codec.JSON;
        ObjectNode root = json.createObjectNode();
        switch (this) {
            case Batch batch -> {
                root.put("kind", "batch");
                ArrayNode array = root.putArray("events");
                for (Event event : batch.events()) {
                    ObjectNode item = array.addObject();
                    item.put("op", event.type().name());
                    item.put("rev", event.version());
                    item.set("object", json.readTree(ResourceCodec.toJson(event.object())));
                    if (event.previousLabels() != null) {
                        ObjectNode labels = item.putObject("previousLabels");
                        event.previousLabels().forEach(labels::put);
                    }
                    if (event.previousFields() != null) {
                        item.set("previousFields", event.previousFields());
                    }
                }
            }
            case Counter counter -> {
                root.put("kind", "counter");
                root.put("day", counter.day());
                root.put("n", counter.n());
            }
            case Compact compact -> {
                root.put("kind", "compact");
                root.put("upTo", compact.upTo());
            }
        }
        return (json.writeValueAsString(root) + "\n").getBytes(StandardCharsets.UTF_8);
    }

    /** Parses a line without its newline; throws a runtime exception when it is not a record. */
    static LogRecord parse(byte[] line) {
        JsonNode root = Codec.JSON.readTree(line);
        String kind = root.get("kind").stringValue();
        return switch (kind) {
            case "batch" -> {
                List<Event> events = new ArrayList<>();
                for (JsonNode item : root.get("events")) {
                    EventType type = EventType.valueOf(item.get("op").stringValue());
                    long rev = item.get("rev").longValue();
                    Resource object = ResourceCodec.fromJson(Codec.JSON.writeValueAsBytes(item.get("object")));
                    Map<String, String> previousLabels = null;
                    JsonNode labels = item.get("previousLabels"); // absent in logs written before it existed
                    if (labels != null) {
                        previousLabels = new HashMap<>();
                        for (Map.Entry<String, JsonNode> label : labels.properties()) {
                            previousLabels.put(label.getKey(), label.getValue().stringValue());
                        }
                    }
                    // absent in logs written before it existed
                    ObjectNode previousFields = (ObjectNode) item.get("previousFields");
                    events.add(new Event(type, ResourceKey.of(object), rev, object, previousLabels, previousFields));
                }
                yield new Batch(events);
            }
            case "counter" ->
                new Counter(root.get("day").stringValue(), root.get("n").longValue());
            case "compact" -> new Compact(root.get("upTo").longValue());
            default -> throw new IllegalStateException("unknown record kind '" + kind + "'");
        };
    }

    /** Holder of the mapper, so that it does not become a public member of the interface. */
    final class Codec {
        private static final JsonMapper JSON = JsonMapper.builder().build();

        private Codec() {}
    }
}
