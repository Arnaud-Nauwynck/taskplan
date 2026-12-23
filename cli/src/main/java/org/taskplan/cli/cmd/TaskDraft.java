package org.taskplan.cli.cmd;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import org.taskplan.client.Json;
import tools.jackson.databind.node.ObjectNode;

/**
 * The flags of {@code taskplan create --title ...} (PRD.md, Agent CLI) turned into a {@code task} body. Ids are already in
 * canonical form and stdin text already read; this class only maps fields and checks the shape of the flags it parses
 * itself ({@code --label k=v}, {@code --size}). Anything else is left to the server's schema.
 */
record TaskDraft(
        String title,
        String spec,
        String kind,
        Integer priority,
        String parent,
        List<String> blockedBy,
        String discoveredFrom,
        List<String> labels,
        String preprompt,
        List<String> contextCommands,
        String shellCommand,
        String status,
        String size,
        String estimate) {

    private static final Pattern NUMBER = Pattern.compile("\\d+(\\.\\d+)?");

    /**
     * The body to POST. {@code spec} is always present (the schema requires it), empty when none was given; optional fields
     * are omitted when not given.
     *
     * @throws IllegalArgumentException when a label is not {@code key=value}
     */
    ObjectNode toBody() {
        ObjectNode body = Json.mapper().createObjectNode();
        body.put("title", title);
        body.put("spec", spec == null ? "" : spec);
        if (kind != null) {
            body.put("kind", kind);
        }
        if (priority != null) {
            body.put("priority", priority);
        }
        if (parent != null) {
            body.put("parent", parent);
        }
        if (blockedBy != null && !blockedBy.isEmpty()) {
            var array = body.putArray("blockedBy");
            blockedBy.forEach(array::add);
        }
        if (discoveredFrom != null) {
            body.put("discoveredFrom", discoveredFrom);
        }
        if (labels != null && !labels.isEmpty()) {
            ObjectNode object = body.putObject("labels");
            parseLabels(labels).forEach(object::put);
        }
        if (preprompt != null) {
            body.put("preprompt", preprompt);
        }
        if (contextCommands != null && !contextCommands.isEmpty()) {
            var array = body.putArray("contextCommands");
            contextCommands.forEach(array::add);
        }
        if (shellCommand != null) {
            body.put("shellCommand", shellCommand);
        }
        if (status != null) {
            body.put("status", status);
        }
        if (size != null) {
            // The schema takes either an enum name (XS..XL) or a number of points.
            if (NUMBER.matcher(size).matches()) {
                body.put("size", Double.parseDouble(size));
            } else {
                body.put("size", size);
            }
        }
        if (estimate != null) {
            body.put("estimatedDuration", estimate);
        }
        return body;
    }

    /** Splits each {@code key=value} at its first {@code =}; the key must be non-empty. */
    static Map<String, String> parseLabels(List<String> labels) {
        Map<String, String> out = new LinkedHashMap<>();
        for (String label : labels) {
            int eq = label.indexOf('=');
            if (eq <= 0) {
                throw new IllegalArgumentException("label must be key=value: '" + label + "'");
            }
            out.put(label.substring(0, eq), label.substring(eq + 1));
        }
        return out;
    }
}
