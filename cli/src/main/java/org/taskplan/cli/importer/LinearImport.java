package org.taskplan.cli.importer;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.taskplan.client.Json;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * Maps Linear issues onto the canonical lines of the native import (PRD.md, Migration and import, Linear column). The input is
 * a <em>bundle</em> per issue, one JSON object per line:
 *
 * <pre>{@code
 * {"issue": <GraphQL Issue node>}
 * }</pre>
 *
 * The node is the one {@link LinearClient} queries: {@code identifier}, {@code title}, {@code description} (Markdown),
 * {@code priority}, {@code estimate}, {@code state {name type}}, {@code labels {nodes {name}}}, {@code project {name}},
 * {@code cycle {number name}}, {@code parent {identifier}}, {@code relations {nodes {type relatedIssue {identifier}}}},
 * {@code inverseRelations {nodes {type issue {identifier}}}}, {@code creator {name}}, {@code assignee {name}}, {@code dueDate},
 * {@code url}, {@code createdAt}, {@code updatedAt} and {@code comments {nodes {body createdAt user {name}}}}. The bundles come
 * from {@link LinearClient} or from a recorded file ({@code --input}), so this mapping runs without the network. The result
 * goes through {@link ImportCommand.Run} like the other importers.
 *
 * <p>Mapping decisions, following the PRD table where it has a row:
 * <ul>
 *   <li>The origin is {@code origin=linear} and {@code origin-id=<IDENTIFIER>} (for example {@code ENG-123}; the PRD form
 *       {@code origin=linear:ENG-123} cannot be a label value, so the key is split across the two labels, as for Jira). The
 *       {@code externalRef.key} keeps {@code ENG-123}. Task ids are the identifiers; a comment is {@code <IDENTIFIER>.comment-<n>}.
 *   <li>Status from the workflow state type: {@code triage} and {@code backlog} → {@code backlog}; {@code unstarted} →
 *       {@code unstarted}; {@code started} → {@code started}; {@code completed} → {@code completed}; {@code canceled} →
 *       {@code canceled}.
 *   <li>Close reason: completed → {@code done}; canceled → {@code wontdo}, or {@code duplicate} when the canceled issue has an
 *       outgoing {@code duplicate} relation to an issue in the input ({@code duplicateOf}). Linear's duplicate is a canceled
 *       issue with that relation, so this is the usual case. A duplicate relation on a completed issue, or to an issue outside
 *       the input, is dropped and listed. {@code outputSummary} is {@code Closed in Linear as <state name>} and
 *       {@code outputFiles} is empty, for every terminal status.
 *   <li>Priority: Urgent 1 → 0, High 2 → 1, Medium 3 → 2, Low 4 → 3; No priority (0) is absent.
 *   <li>Kind: Linear has no issue type. A label {@code type=<name>} sets the kind when the name is {@code bug}, {@code feature},
 *       {@code task}, {@code epic} or {@code chore}; any other {@code type} label is dropped and listed. Without one the kind is
 *       {@code task}. The {@code type} label is consumed, not kept as a label.
 *   <li>Parent: {@code parent} (a sub-issue of). {@code blockedBy}: the incoming {@code blocks} relations (the issue at the other
 *       end blocks this one). {@code relatedTo}: {@code related} relations, in either direction. Any other relation type
 *       (for example {@code similar}) is dropped and listed. A target outside the input is dropped and listed.
 *   <li>Labels: each Linear label keeps its pair as {@code key=value} (a bare label {@code t} becomes {@code t=true}). The
 *       project becomes {@code project=<name>}, the cycle {@code cycle=<name>} (or {@code Cycle <number>} when unnamed), the
 *       assignee {@code assignee=<name>} and the due date {@code due=YYYY-MM-DD}. A reserved key is prefixed with {@code src-}.
 *   <li>Size: the estimate (points) when it is a number. There is no estimated duration.
 *   <li>Description: Markdown, kept as the spec. Comments: in order, with the author and date as a line at the start of the
 *       body ({@code *Originally by <name>, <date>*}).
 *   <li>{@code externalRef} keeps {@code system=linear}, {@code key}, {@code url}, {@code author} (the creator), and the
 *       {@code createdAt} and {@code updatedAt} timestamps.
 * </ul>
 */
public final class LinearImport {

    /** Value of the label {@code origin} for Linear imports. */
    public static final String ORIGIN = "linear";

    /** Kinds a {@code type=<name>} label may set. */
    private static final Set<String> KINDS = Set.of("bug", "feature", "task", "epic", "chore");

    private LinearImport() {}

    /**
     * One bundle per non-blank line; each must be a JSON object whose {@code issue} is an object with a string
     * {@code identifier}.
     *
     * @throws IllegalArgumentException naming the line that is not a bundle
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
            if (!node.isObject()
                    || !node.path("issue").isObject()
                    || text(node.path("issue"), "identifier").isEmpty()) {
                throw new IllegalArgumentException(
                        "line " + number + ": a bundle needs an object field issue with an identifier");
            }
            out.add(node);
        }
        return out;
    }

    /**
     * Maps the bundles of one Linear team.
     *
     * @throws IllegalArgumentException for a duplicate issue or an identifier that cannot be a label value
     */
    public static BeadsImport.Converted convert(List<JsonNode> bundles) {
        List<ObjectNode> dropped = new ArrayList<>();
        Map<String, JsonNode> issues = new LinkedHashMap<>();
        for (JsonNode bundle : bundles) {
            String key = text(bundle.get("issue"), "identifier");
            if (!Jsonl.isLabelValue(key)) {
                throw new IllegalArgumentException(
                        "issue identifier '" + key + "' cannot be kept as the origin-id label value");
            }
            if (issues.put(key, bundle.get("issue")) != null) {
                throw new IllegalArgumentException("issue " + key + " appears twice in the input");
            }
        }
        List<JsonNode> tasks = new ArrayList<>();
        List<JsonNode> comments = new ArrayList<>();
        for (Map.Entry<String, JsonNode> entry : issues.entrySet()) {
            tasks.add(task(entry.getValue(), issues.keySet(), dropped));
            comments.addAll(
                    comments(entry.getKey(), entry.getValue().path("comments").path("nodes")));
        }
        List<JsonNode> lines = new ArrayList<>(tasks);
        lines.addAll(comments);
        return new BeadsImport.Converted(lines, dropped);
    }

    private static ObjectNode task(JsonNode issue, Set<String> keys, List<ObjectNode> dropped) {
        String key = text(issue, "identifier");
        ObjectNode line = Json.mapper().createObjectNode();
        line.put("type", "task");
        line.put("id", key);
        line.put("title", JiraImport.singleLine(text(issue, "title")));
        line.put("spec", issue.path("description").asString("").strip());
        line.put("preprompt", "");
        line.putArray("contextCommands");
        ObjectNode labels = line.putObject("labels");

        line.put("kind", kind(issue, key, dropped));
        Integer priority = priority(issue.path("priority").asInt(0));
        if (priority != null) {
            line.put("priority", priority);
        }
        JsonNode estimate = issue.get("estimate");
        if (estimate != null && estimate.isNumber() && estimate.asDouble() >= 0) {
            line.set("size", estimate);
        }
        addLabels(issue, labels, key, dropped);
        addParent(issue, key, keys, line, dropped);
        String duplicateOf = addRelations(issue, key, keys, line, dropped);

        String stateType = text(issue.path("state"), "type");
        String stateName = text(issue.path("state"), "name");
        String status = switch (stateType) {
            case "triage", "backlog" -> "backlog";
            case "started" -> "started";
            case "completed" -> "completed";
            case "canceled" -> "canceled";
            default -> "unstarted";
        };
        line.put("status", status);
        if ("completed".equals(status) || "canceled".equals(status)) {
            boolean duplicate = "canceled".equals(status) && duplicateOf != null && keys.contains(duplicateOf);
            if (duplicate) {
                line.put("closeReason", "duplicate");
                line.put("duplicateOf", duplicateOf);
            } else {
                line.put("closeReason", "canceled".equals(status) ? "wontdo" : "done");
            }
            line.put("outputSummary", stateName.isEmpty() ? "Closed in Linear" : "Closed in Linear as " + stateName);
            line.putArray("outputFiles");
        }
        if (duplicateOf != null && !line.has("duplicateOf")) {
            String reason =
                    keys.contains(duplicateOf) ? "duplicate link without a canceled status" : "target not in the input";
            JiraImport.drop(dropped, key, "duplicateOf", duplicateOf, reason);
        }

        ObjectNode externalRef = line.putObject("externalRef");
        externalRef.put("system", "linear");
        externalRef.put("key", key);
        String url = text(issue, "url");
        if (!url.isEmpty()) {
            externalRef.put("url", url);
        }
        String creator = text(issue.path("creator"), "name");
        if (!creator.isEmpty()) {
            externalRef.put("author", creator);
        }
        putDate(externalRef, "createdAt", text(issue, "createdAt"));
        putDate(externalRef, "updatedAt", text(issue, "updatedAt"));
        return line;
    }

    /** The kind from the {@code type=<name>} label; any other {@code type} value is dropped and listed. */
    private static String kind(JsonNode issue, String from, List<ObjectNode> dropped) {
        String kind = null;
        for (JsonNode label : issue.path("labels").path("nodes")) {
            String raw = text(label, "name");
            int cut = JiraImport.indexOfSeparator(raw);
            if (cut < 0 || !"type".equals(raw.substring(0, cut).strip())) {
                continue;
            }
            String value = raw.substring(cut + 1).strip().toLowerCase(Locale.ROOT);
            if (KINDS.contains(value)) {
                kind = value;
            } else {
                JiraImport.drop(dropped, from, "labels", raw, "type label has no kind mapping");
            }
        }
        return kind == null ? "task" : kind;
    }

    /** The PRD priority: Urgent 0, High 1, Medium 2, Low 3 (Linear 1–4); No priority is absent. */
    static Integer priority(int linear) {
        return switch (linear) {
            case 1 -> 0;
            case 2 -> 1;
            case 3 -> 2;
            case 4 -> 3;
            default -> null;
        };
    }

    /** Labels, project, cycle, assignee and due date, each as a label of the target. The {@code type} label is not kept. */
    private static void addLabels(JsonNode issue, ObjectNode labels, String from, List<ObjectNode> dropped) {
        for (JsonNode label : issue.path("labels").path("nodes")) {
            String raw = text(label, "name");
            if (raw.isEmpty()) {
                continue;
            }
            int cut = JiraImport.indexOfSeparator(raw);
            String key = cut < 0 ? raw : raw.substring(0, cut);
            if ("type".equals(key.strip())) {
                continue;
            }
            JiraImport.putLabel(labels, key, cut < 0 ? "true" : raw.substring(cut + 1), from, raw, dropped);
        }
        String project = text(issue.path("project"), "name");
        if (!project.isEmpty()) {
            JiraImport.putLabel(labels, "project", project, from, project, dropped);
        }
        JsonNode cycle = issue.path("cycle");
        String cycleName = text(cycle, "name");
        if (cycle.isObject() && (!cycleName.isEmpty() || cycle.hasNonNull("number"))) {
            String name = cycleName.isEmpty() ? "Cycle " + cycle.get("number").asString() : cycleName;
            JiraImport.putLabel(labels, "cycle", name, from, name, dropped);
        }
        String assignee = text(issue.path("assignee"), "name");
        if (!assignee.isEmpty()) {
            JiraImport.putLabel(labels, "assignee", assignee, from, assignee, dropped);
        }
        String due = text(issue, "dueDate");
        if (!due.isEmpty()) {
            JiraImport.putLabel(labels, "due", due, from, due, dropped);
        }
    }

    /** The parent is the {@code parent} issue; one outside the input is dropped and listed. */
    private static void addParent(
            JsonNode issue, String from, Set<String> keys, ObjectNode line, List<ObjectNode> dropped) {
        String target = text(issue.path("parent"), "identifier");
        if (target.isEmpty() || target.equals(from)) {
            return;
        }
        if (keys.contains(target)) {
            line.put("parent", target);
        } else {
            JiraImport.drop(dropped, from, "parent", target, "target not in the input");
        }
    }

    /**
     * The relations: incoming {@code blocks} → {@code blockedBy}; {@code related} in either direction → {@code relatedTo}.
     * Outgoing {@code blocks} is recorded on the blocked issue, so it is skipped here. The outgoing {@code duplicate} target is
     * returned for {@link #task} to decide. Any other outgoing relation type is dropped and listed.
     */
    private static String addRelations(
            JsonNode issue, String from, Set<String> keys, ObjectNode line, List<ObjectNode> dropped) {
        Set<String> blockers = new LinkedHashSet<>();
        Set<String> related = new LinkedHashSet<>();
        String duplicateOf = null;
        for (JsonNode relation : issue.path("inverseRelations").path("nodes")) {
            String type = text(relation, "type");
            String other = text(relation.path("issue"), "identifier");
            if ("blocks".equals(type)) {
                blockers.add(other);
            } else if ("related".equals(type)) {
                related.add(other);
            }
        }
        for (JsonNode relation : issue.path("relations").path("nodes")) {
            String type = text(relation, "type");
            String other = text(relation.path("relatedIssue"), "identifier");
            switch (type) {
                case "related" -> related.add(other);
                case "duplicate" -> duplicateOf = other.isEmpty() ? null : other;
                case "blocks" -> {
                    // Recorded on the blocked issue (its inverse relation).
                }
                default -> JiraImport.drop(dropped, from, "relations", type, "relation type has no mapping");
            }
        }
        JiraImport.addReferences(line, "blockedBy", blockers, from, keys, dropped);
        JiraImport.addReferences(line, "relatedTo", related, from, keys, dropped);
        return duplicateOf;
    }

    /** Comments in order: id {@code <IDENTIFIER>.comment-<n>}, with the author and date at the start of the body. */
    private static List<JsonNode> comments(String taskId, JsonNode nodes) {
        List<JsonNode> out = new ArrayList<>();
        int number = 0;
        for (JsonNode comment : nodes) {
            number++;
            String author = text(comment.path("user"), "name");
            String date = text(comment, "createdAt");
            ObjectNode line = Json.mapper().createObjectNode();
            line.put("type", "comment");
            line.put("id", taskId + ".comment-" + number);
            line.put("task", taskId);
            line.put("kind", "comment");
            line.put(
                    "body",
                    "*Originally by " + (author.isEmpty() ? "unknown" : author) + (date.isEmpty() ? "" : ", " + date)
                            + "*\n\n" + comment.path("body").asString("").strip());
            line.putObject("labels");
            out.add(line);
        }
        return out;
    }

    private static void putDate(ObjectNode target, String name, String value) {
        if (!value.isEmpty()) {
            target.put(name, value);
        }
    }

    private static String text(JsonNode node, String name) {
        return node.path(name).asString("").strip();
    }
}
