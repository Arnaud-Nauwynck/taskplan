package org.taskplan.cli.importer;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import org.taskplan.client.Json;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * Maps a Beads export ({@code bd export}, one JSON object per issue) onto the canonical lines of the native import
 * (PRD.md, Migration and import, per-system table for Beads). The result goes through {@link ImportCommand.Run}, so the
 * two-pass references, the idempotent re-run and the report are the same as for a native file.
 *
 * <p>Mapping decisions beyond the PRD table:
 * <ul>
 *   <li>Issue ids are kept as the source ids; a comment gets the id {@code <issue>.comment-<n>} (label values cannot hold
 *       {@code #}).
 *   <li>{@code closeReason duplicate} needs a {@code duplicateOf} that is imported, so a duplicate without one becomes
 *       {@code wontdo} with label {@code origin-reason=duplicate}.
 *   <li>A reference whose target is not in the file is dropped here and listed; the second of two single-valued
 *       references of one kind is dropped too.
 * </ul>
 */
public final class BeadsImport {

    /** Value of the label {@code origin} for Beads imports. */
    public static final String ORIGIN = "beads";

    /** Label keys the importer writes itself; a source label with one of these keys is prefixed with {@code src-}. */
    private static final Set<String> RESERVED = Set.of(
            "origin",
            "origin-id",
            "origin-status",
            "origin-reason",
            "ready",
            "dagError",
            "review",
            "task",
            "workspace");

    private static final Set<String> SIZES = Set.of("XS", "S", "M", "L", "XL");

    /** Source labels kept per task; the four origin labels and {@code assignee} fit in the 64 the server allows. */
    private static final int MAX_SOURCE_LABELS = 58;

    private static final int MAX_NAME_LENGTH = 63;

    private static final Pattern INVALID_CHARS = Pattern.compile("[^A-Za-z0-9_.-]+");

    private static final Pattern DUPLICATE = Pattern.compile("(?i)duplicat");

    private static final Pattern WONTDO =
            Pattern.compile("(?i)won'?t|wontdo|wontfix|not planned|cancel|obsolete|abandon|invalid");

    /** The mapped lines (tasks first, then their comments) and the fields dropped while mapping. */
    public record Converted(List<JsonNode> lines, List<ObjectNode> dropped) {}

    private BeadsImport() {}

    /**
     * One JSON object per non-blank line, each with a string {@code id}.
     *
     * @throws IllegalArgumentException naming the line that is not a JSON object with an id
     */
    public static List<JsonNode> parse(String text) {
        List<JsonNode> out = new ArrayList<>();
        int number = 0;
        for (String raw : text.split("\n")) {
            number++;
            String line = raw.strip();
            if (line.isEmpty()) {
                continue;
            }
            JsonNode node;
            try {
                node = Json.mapper().readTree(line);
            } catch (RuntimeException e) {
                throw new IllegalArgumentException("line " + number + " is not JSON: " + e.getMessage(), e);
            }
            if (!node.isObject() || !node.path("id").isString()) {
                throw new IllegalArgumentException("line " + number + ": a Beads issue needs a string field id");
            }
            out.add(node);
        }
        return out;
    }

    /**
     * Maps the issues of one export.
     *
     * @throws IllegalArgumentException for a duplicate issue id or an id that cannot be kept as a label value
     */
    public static Converted convert(List<JsonNode> records) {
        List<ObjectNode> dropped = new ArrayList<>();
        Map<String, JsonNode> issues = new LinkedHashMap<>();
        for (JsonNode record : records) {
            String id = record.get("id").asString();
            if (record.has("_type") && !"issue".equals(record.get("_type").asString())) {
                drop(dropped, "record/" + id, "_type", record.get("_type").asString(), "not an issue record");
                continue;
            }
            if (!Jsonl.isLabelValue(id)) {
                throw new IllegalArgumentException("issue id '" + id + "' cannot be kept as the origin-id label value");
            }
            if (issues.put(id, record) != null) {
                throw new IllegalArgumentException("issue " + id + " appears twice in the file");
            }
        }
        Set<String> known = issues.keySet();
        List<JsonNode> tasks = new ArrayList<>();
        List<JsonNode> comments = new ArrayList<>();
        for (JsonNode issue : issues.values()) {
            tasks.add(task(issue, known, dropped));
            comments.addAll(comments(issue, dropped));
        }
        List<JsonNode> lines = new ArrayList<>(tasks);
        lines.addAll(comments);
        return new Converted(lines, dropped);
    }

    private static ObjectNode task(JsonNode issue, Set<String> known, List<ObjectNode> dropped) {
        String id = text(issue, "id");
        String from = "task/" + id;
        ObjectNode line = Json.mapper().createObjectNode();
        line.put("type", "task");
        line.put("id", id);
        line.put("title", singleLine(text(issue, "title")));
        line.put("spec", spec(issue));
        line.put("preprompt", "");
        line.putArray("contextCommands");
        line.put("kind", kind(text(issue, "issue_type")));
        ObjectNode labels = Json.mapper().createObjectNode();
        line.set("labels", labels);

        String status = text(issue, "status");
        line.put("status", statusOf(status));
        if (!"open".equals(status) && !"in_progress".equals(status) && !"closed".equals(status)) {
            labels.put("origin-status", clean(status));
        }

        JsonNode priority = issue.get("priority");
        if (priority != null && !priority.isNull()) {
            if (priority.isIntegralNumber() && priority.asInt() >= 0 && priority.asInt() <= 4) {
                line.put("priority", priority.asInt());
            } else {
                drop(dropped, from, "priority", priority.toString(), "priority outside 0-4");
            }
        }

        addSourceLabels(issue, line, labels, from, dropped);
        if (!text(issue, "assignee").isEmpty()) {
            putLabel(labels, "assignee", clean(text(issue, "assignee")), from, dropped, "assignee");
        }
        if (!line.has("size")
                && issue.get("estimate") != null
                && issue.get("estimate").isNumber()) {
            line.set("size", issue.get("estimate"));
        }

        addReferences(issue, id, known, line, dropped);

        if ("closed".equals(status)) {
            String reason = text(issue, "close_reason");
            line.put("outputSummary", reason.isEmpty() ? "Imported from Beads" : reason);
            line.putArray("outputFiles");
            line.put("closeReason", closeReasonOf(reason, line, labels));
        }

        ObjectNode externalRef = line.putObject("externalRef");
        externalRef.put("system", "beads");
        externalRef.put("key", id);
        putIfPresent(externalRef, "author", issue, "created_by");
        putIfPresent(externalRef, "createdAt", issue, "created_at");
        putIfPresent(externalRef, "updatedAt", issue, "updated_at");
        return line;
    }

    /** The PRD close mapping: duplicate needs a {@code duplicateOf} in the line; a won't-do reason is {@code wontdo}. */
    private static String closeReasonOf(String reason, ObjectNode line, ObjectNode labels) {
        if (DUPLICATE.matcher(reason).find()) {
            if (line.has("duplicateOf")) {
                return "duplicate";
            }
            labels.put("origin-reason", "duplicate");
            return "wontdo";
        }
        if (WONTDO.matcher(reason).find()) {
            return "wontdo";
        }
        return "done";
    }

    /** Dependencies of {@code issue}: the ones whose target is in the file become references, the rest are dropped. */
    private static void addReferences(
            JsonNode issue, String id, Set<String> known, ObjectNode line, List<ObjectNode> dropped) {
        String from = "task/" + id;
        Map<String, Set<String>> many = new LinkedHashMap<>();
        Map<String, String> single = new LinkedHashMap<>();
        for (JsonNode dep : issue.path("dependencies")) {
            if (dep.has("issue_id") && !id.equals(dep.get("issue_id").asString())) {
                continue;
            }
            String type = dep.path("type").asString("");
            String target = dep.path("depends_on_id").asString("");
            String field = switch (type) {
                case "blocks" -> "blockedBy";
                case "related" -> "relatedTo";
                case "parent-child" -> "parent";
                case "discovered-from" -> "discoveredFrom";
                case "duplicates" -> "duplicateOf";
                default -> null;
            };
            if (field == null) {
                drop(dropped, from, type, target, "dependency type has no taskplan field");
                continue;
            }
            if (target.equals(id)) {
                drop(dropped, from, field, target, "self reference");
                continue;
            }
            if (!known.contains(target)) {
                drop(dropped, from, field, target, "target not in the file");
                continue;
            }
            if (field.equals("blockedBy") || field.equals("relatedTo")) {
                many.computeIfAbsent(field, k -> new LinkedHashSet<>()).add(target);
            } else if (single.containsKey(field)) {
                drop(dropped, from, field, target, "a second " + field + " is not kept");
            } else {
                single.put(field, target);
            }
        }
        many.forEach((field, targets) -> {
            ArrayNode list = line.putArray(field);
            targets.forEach(list::add);
        });
        single.forEach((field, target) -> line.put(field, target));
    }

    /** Labels of the source: {@code key:value} or {@code key=value} keep their pair, a bare tag becomes {@code tag=true}. */
    private static void addSourceLabels(
            JsonNode issue, ObjectNode line, ObjectNode labels, String from, List<ObjectNode> dropped) {
        JsonNode source = issue.get("labels");
        if (source == null || !source.isArray()) {
            return;
        }
        int kept = 0;
        for (JsonNode raw : source) {
            String label = raw.asString("");
            int cut = indexOfSeparator(label);
            String key = clean(cut < 0 ? label : label.substring(0, cut));
            String value = cut < 0 ? "true" : clean(label.substring(cut + 1));
            if (key.isEmpty()) {
                drop(dropped, from, "labels", label, "label has no usable key");
                continue;
            }
            if ("size".equals(key) && (SIZES.contains(value))) {
                line.put("size", value);
                continue;
            }
            if (RESERVED.contains(key)) {
                key = clean("src-" + key);
            }
            if (kept >= MAX_SOURCE_LABELS) {
                drop(dropped, from, "labels", label, "too many labels");
                continue;
            }
            if (putLabel(labels, key, value, from, dropped, label)) {
                kept++;
            }
        }
    }

    private static boolean putLabel(
            ObjectNode labels, String key, String value, String from, List<ObjectNode> dropped, String shown) {
        if (labels.has(key)) {
            drop(dropped, from, "labels", shown, "duplicate label key " + key);
            return false;
        }
        labels.put(key, value);
        return true;
    }

    private static int indexOfSeparator(String label) {
        int colon = label.indexOf(':');
        int equals = label.indexOf('=');
        if (colon < 0) {
            return equals;
        }
        return equals < 0 ? colon : Math.min(colon, equals);
    }

    /** Comments of {@code issue} as comment lines of the same plan, each with the author and date in its body. */
    private static List<JsonNode> comments(JsonNode issue, List<ObjectNode> dropped) {
        List<JsonNode> out = new ArrayList<>();
        JsonNode source = issue.get("comments");
        if (source == null || !source.isArray()) {
            return out;
        }
        String id = text(issue, "id");
        int number = 0;
        for (JsonNode comment : source) {
            number++;
            String commentId = id + ".comment-" + number;
            if (!Jsonl.isLabelValue(commentId)) {
                drop(dropped, "task/" + id, "comments", commentId, "comment id too long to keep");
                continue;
            }
            String author = comment.path("author").asString("");
            String date = comment.path("created_at").asString("");
            String text = comment.has("text")
                    ? comment.get("text").asString("")
                    : comment.path("body").asString("");
            ObjectNode line = Json.mapper().createObjectNode();
            line.put("type", "comment");
            line.put("id", commentId);
            line.put("task", id);
            line.put("kind", "comment");
            line.put(
                    "body",
                    "*Originally by " + (author.isEmpty() ? "unknown" : author) + (date.isEmpty() ? "" : ", " + date)
                            + "*\n\n" + text);
            line.putObject("labels");
            out.add(line);
        }
        return out;
    }

    private static String spec(JsonNode issue) {
        StringBuilder spec = new StringBuilder(text(issue, "description").strip());
        section(spec, "Design", text(issue, "design"));
        section(spec, "Acceptance criteria", text(issue, "acceptance_criteria"));
        section(spec, "Notes", text(issue, "notes"));
        return spec.toString();
    }

    private static void section(StringBuilder spec, String heading, String value) {
        if (value.isBlank()) {
            return;
        }
        if (!spec.isEmpty()) {
            spec.append("\n\n");
        }
        spec.append("## ").append(heading).append("\n\n").append(value.strip());
    }

    private static String statusOf(String status) {
        return switch (status) {
            case "in_progress" -> "started";
            case "closed" -> "completed";
            default -> "unstarted";
        };
    }

    private static String kind(String issueType) {
        return issueType.isEmpty() ? "task" : issueType;
    }

    private static void putIfPresent(ObjectNode target, String name, JsonNode source, String sourceName) {
        String value = text(source, sourceName);
        if (!value.isEmpty()) {
            target.put(name, value);
        }
    }

    /**
     * Makes {@code raw} a label key or value: characters outside the label alphabet become {@code -}, both ends are trimmed
     * to alphanumerics and the result is cut to 63 characters.
     */
    static String clean(String raw) {
        String out = INVALID_CHARS.matcher(raw.strip()).replaceAll("-");
        out = out.replaceAll("^[^A-Za-z0-9]+", "").replaceAll("[^A-Za-z0-9]+$", "");
        if (out.length() > MAX_NAME_LENGTH) {
            out = out.substring(0, MAX_NAME_LENGTH).replaceAll("[^A-Za-z0-9]+$", "");
        }
        return out;
    }

    private static void drop(List<ObjectNode> dropped, String from, String field, String to, String reason) {
        dropped.add(Json.mapper()
                .createObjectNode()
                .put("from", from)
                .put("field", field)
                .put("to", to)
                .put("reason", reason));
    }

    private static String singleLine(String value) {
        return value.replaceAll("\\s*[\\r\\n]+\\s*", " ").strip();
    }

    private static String text(JsonNode node, String name) {
        return node.path(name).asString("").strip();
    }
}
