package org.taskplan.cli.importer;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import org.taskplan.client.Json;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * Maps Jira issues onto the canonical lines of the native import (PRD.md, Migration and import, Jira column). The input is a
 * <em>bundle</em> per issue, one JSON object per line:
 *
 * <pre>{@code
 * {"issue": <REST issue, requested with fields=*all>, "comments": [<REST comment>...]}
 * }</pre>
 *
 * {@code comments} is absent or empty when the issue has none. Blockers, relations and the duplicate target come from the
 * issue's own {@code issuelinks}. The bundles come from {@link JiraClient} or from a recorded file ({@code --input}), so this
 * mapping runs without the network. The result goes through {@link ImportCommand.Run} like the other importers.
 *
 * <p>Mapping decisions beyond the PRD table:
 * <ul>
 *   <li>The origin is {@code origin=jira} and {@code origin-id=<KEY>} (the PRD form {@code origin=jira:PROJ-7} cannot be a
 *       label value, so the key is split across the two labels, as the GitHub importer does). The {@code externalRef.key}
 *       keeps the PRD form {@code PROJ-7}. Task ids are the issue keys; a comment is {@code <KEY>.comment-<n>}.
 *   <li>Status comes from the status category: To Do ({@code new}) → {@code unstarted}, In Progress
 *       ({@code indeterminate}) → {@code started}, Done ({@code done}) → {@code completed}. A Done issue whose resolution is
 *       a won't-do kind ({@code Won't Do}, {@code Won't Fix}, {@code Cannot Reproduce}, {@code Incomplete}, {@code Obsolete},
 *       {@code Declined}) becomes {@code canceled} with {@code closeReason wontdo}; the extra names beyond "Won't Do" are a
 *       decision of this importer, not in the PRD table.
 *   <li>A Done issue with resolution {@code Duplicate} gets {@code closeReason duplicate} and {@code duplicateOf} the target
 *       of its outward {@code Duplicate} link, when that target is in the input. Without such a target the close reason
 *       becomes {@code wontdo} with label {@code origin-reason=duplicate}, since {@code duplicate} requires {@code duplicateOf}.
 *   <li>{@code outputSummary} is {@code Closed in Jira as <resolution>} (or {@code Closed in Jira}) and {@code outputFiles} is
 *       empty, for every terminal status.
 *   <li>Priority: Highest 0, High 1, Medium 2, Low 3, Lowest 4; an unset or unknown priority is absent.
 *   <li>Kind: Epic → {@code epic}, Story → {@code feature}, Bug → {@code bug}, Task, Sub-task and Subtask → {@code task}. Any
 *       other issue type is dropped and listed, and the kind is {@code task}.
 *   <li>Parent: {@code fields.parent} (the next-gen and sub-task parent), else the epic link field of the instance
 *       ({@link Fields#epicLink()}, classic projects). Relations: {@code Blocks} (the inward side, {@code is blocked by}) →
 *       {@code blockedBy}; {@code Relates} → {@code relatedTo}. Any other link type is dropped and listed. A target outside
 *       the input is dropped and listed.
 *   <li>Labels: each Jira label keeps its pair as {@code key=value} (a bare label {@code t} becomes {@code t=true}); each
 *       component becomes {@code component-<name>=true}, each fix version {@code fixVersion-<name>=true}, each sprint
 *       {@code sprint-<name>=true}; the due date becomes {@code due=YYYY-MM-DD}; the assignee's display name becomes {@code assignee=<name>}. A label whose key is reserved is
 *       prefixed with {@code src-}. Names are cut to the label alphabet by {@link BeadsImport#clean}.
 *   <li>Size: the story points field ({@link Fields#storyPoints()}) when it is a number. {@code estimatedDuration}: the
 *       original estimate ({@code timeoriginalestimate}, in seconds) as an ISO 8601 duration.
 *   <li>Description: Jira Cloud's ADF document is converted to Markdown (paragraphs, headings, lists, code blocks, quotes, rules,
 *       bold, italic, code, links, mentions); a plain string is kept as is. Panels, tables and media are reduced to their text.
 *   <li>Comments: in order, with the original author and date as a line at the start of the body.
 * </ul>
 */
public final class JiraImport {

    /** Value of the label {@code origin} for Jira imports. */
    public static final String ORIGIN = "jira";

    /**
     * The custom fields of one Jira site: their ids differ per instance, so the command takes them as options. The default
     * ids are the ones Jira Cloud gives the Epic Link, Sprint and Story point estimate fields.
     */
    public record Fields(String epicLink, String sprint, String storyPoints) {

        public static final Fields DEFAULT = new Fields("customfield_10014", "customfield_10020", "customfield_10016");
    }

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

    private static final Map<String, String> ISSUE_TYPES = Map.of(
            "epic", "epic",
            "story", "feature",
            "bug", "bug",
            "task", "task",
            "sub-task", "task",
            "subtask", "task");

    private static final Map<String, Integer> PRIORITIES = Map.of(
            "highest", 0,
            "high", 1,
            "medium", 2,
            "low", 3,
            "lowest", 4);

    /** Resolutions of a Done issue that close it as won't do. Lower-cased. */
    private static final Set<String> WONT_DO = Set.of(
            "won't do", "won't fix", "wont do", "wontfix", "cannot reproduce", "incomplete", "obsolete", "declined");

    /** Labels kept per task; the origin labels fit in the 50 the server allows. */
    private static final int MAX_LABELS = 44;

    /** A trailing offset without a colon ({@code +0000}), which RFC 3339 parsers reject. */
    private static final Pattern OFFSET = Pattern.compile("([+-]\\d{2})(\\d{2})$");

    private JiraImport() {}

    /**
     * One bundle per non-blank line; each must be a JSON object whose {@code issue} is an object with a string {@code key}.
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
                    || text(node.path("issue"), "key").isEmpty()) {
                throw new IllegalArgumentException(
                        "line " + number + ": a bundle needs an object field issue with a key");
            }
            out.add(node);
        }
        return out;
    }

    /**
     * Maps the bundles of one Jira site.
     *
     * @throws IllegalArgumentException for a duplicate issue or a key that cannot be a label value
     */
    public static BeadsImport.Converted convert(List<JsonNode> bundles, Fields fields) {
        List<ObjectNode> dropped = new ArrayList<>();
        Map<String, JsonNode> issues = new LinkedHashMap<>();
        for (JsonNode bundle : bundles) {
            String key = text(bundle.get("issue"), "key");
            if (!Jsonl.isLabelValue(key)) {
                throw new IllegalArgumentException(
                        "issue key '" + key + "' cannot be kept as the origin-id label value");
            }
            if (issues.put(key, bundle) != null) {
                throw new IllegalArgumentException("issue " + key + " appears twice in the input");
            }
        }
        List<JsonNode> tasks = new ArrayList<>();
        List<JsonNode> comments = new ArrayList<>();
        for (Map.Entry<String, JsonNode> entry : issues.entrySet()) {
            JsonNode bundle = entry.getValue();
            tasks.add(task(bundle, issues.keySet(), fields, dropped));
            comments.addAll(comments(entry.getKey(), bundle.path("comments")));
        }
        List<JsonNode> lines = new ArrayList<>(tasks);
        lines.addAll(comments);
        return new BeadsImport.Converted(lines, dropped);
    }

    private static ObjectNode task(JsonNode bundle, Set<String> keys, Fields fields, List<ObjectNode> dropped) {
        JsonNode issue = bundle.get("issue");
        String key = text(issue, "key");
        JsonNode f = issue.path("fields");
        ObjectNode line = Json.mapper().createObjectNode();
        line.put("type", "task");
        line.put("id", key);
        line.put("title", singleLine(text(f, "summary")));
        line.put("spec", toText(f.get("description")));
        line.put("preprompt", "");
        line.putArray("contextCommands");
        ObjectNode labels = line.putObject("labels");

        line.put("kind", kind(f, key, dropped));
        Integer priority = PRIORITIES.get(text(f.path("priority"), "name").toLowerCase(Locale.ROOT));
        if (priority != null) {
            line.put("priority", priority);
        }
        JsonNode points = f.get(fields.storyPoints());
        if (points != null && points.isNumber() && points.asDouble() >= 0) {
            line.set("size", points);
        }
        JsonNode estimate = f.get("timeoriginalestimate");
        if (estimate != null && estimate.isIntegralNumber() && estimate.asLong() > 0) {
            line.put("estimatedDuration", Duration.ofSeconds(estimate.asLong()).toString());
        }
        addLabels(f, labels, key, fields, dropped);

        addParent(f, key, keys, fields, line, dropped);
        String duplicateOf = addLinks(f, key, keys, line, dropped);

        String resolution = text(f.path("resolution"), "name");
        String resolutionKey = resolution.toLowerCase(Locale.ROOT);
        String category = text(f.path("status").path("statusCategory"), "key");
        String status = switch (category) {
            case "done" -> WONT_DO.contains(resolutionKey) ? "canceled" : "completed";
            case "indeterminate" -> "started";
            default -> "unstarted";
        };
        line.put("status", status);
        if ("completed".equals(status) || "canceled".equals(status)) {
            String closeReason;
            if ("canceled".equals(status)) {
                closeReason = "wontdo";
            } else if ("duplicate".equals(resolutionKey)) {
                if (duplicateOf != null && keys.contains(duplicateOf)) {
                    closeReason = "duplicate";
                    line.put("duplicateOf", duplicateOf);
                } else {
                    closeReason = "wontdo";
                    labels.put("origin-reason", "duplicate");
                }
            } else {
                closeReason = "done";
            }
            line.put("closeReason", closeReason);
            line.put("outputSummary", resolution.isEmpty() ? "Closed in Jira" : "Closed in Jira as " + resolution);
            line.putArray("outputFiles");
        }
        if (duplicateOf != null && !line.has("duplicateOf")) {
            if (!keys.contains(duplicateOf)) {
                drop(dropped, key, "duplicateOf", duplicateOf, "target not in the input");
            } else {
                drop(dropped, key, "duplicateOf", duplicateOf, "duplicate link without a duplicate resolution");
            }
        }

        ObjectNode externalRef = line.putObject("externalRef");
        externalRef.put("system", "jira");
        externalRef.put("key", key);
        String base = siteOf(text(issue, "self"));
        if (!base.isEmpty()) {
            externalRef.put("url", base + "/browse/" + key);
        }
        String creator = text(f.path("creator"), "displayName");
        if (!creator.isEmpty()) {
            externalRef.put("author", creator);
        }
        putDate(externalRef, "createdAt", text(f, "created"));
        putDate(externalRef, "updatedAt", text(f, "updated"));
        return line;
    }

    /** The kind from the issue type; an unmapped type is dropped and listed, and the kind is {@code task}. */
    private static String kind(JsonNode f, String from, List<ObjectNode> dropped) {
        String name = text(f.path("issuetype"), "name").toLowerCase(Locale.ROOT);
        String kind = ISSUE_TYPES.get(name);
        if (kind != null) {
            return kind;
        }
        if (!name.isEmpty()) {
            drop(dropped, from, "issuetype", name, "issue type has no kind mapping");
        }
        return "task";
    }

    /** Labels, components, fix versions, sprints, the due date and the assignee, each as a label of the target. */
    private static void addLabels(JsonNode f, ObjectNode labels, String from, Fields fields, List<ObjectNode> dropped) {
        for (JsonNode label : f.path("labels")) {
            String raw = label.asString("").strip();
            if (raw.isEmpty()) {
                continue;
            }
            int cut = indexOfSeparator(raw);
            if (cut < 0) {
                putLabel(labels, raw, "true", from, raw, dropped);
            } else {
                putLabel(labels, raw.substring(0, cut), raw.substring(cut + 1), from, raw, dropped);
            }
        }
        for (JsonNode component : f.path("components")) {
            putLabel(labels, "component-" + text(component, "name"), "true", from, text(component, "name"), dropped);
        }
        for (JsonNode version : f.path("fixVersions")) {
            putLabel(labels, "fixVersion-" + text(version, "name"), "true", from, text(version, "name"), dropped);
        }
        JsonNode sprints = f.get(fields.sprint());
        if (sprints != null && sprints.isObject()) {
            putLabel(labels, "sprint-" + text(sprints, "name"), "true", from, text(sprints, "name"), dropped);
        } else if (sprints != null && sprints.isArray()) {
            for (JsonNode sprint : sprints) {
                putLabel(labels, "sprint-" + text(sprint, "name"), "true", from, text(sprint, "name"), dropped);
            }
        }
        String due = text(f, "duedate");
        if (!due.isEmpty()) {
            putLabel(labels, "due", due, from, due, dropped);
        }
        String assignee = text(f.path("assignee"), "displayName");
        if (!assignee.isEmpty()) {
            putLabel(labels, "assignee", assignee, from, assignee, dropped);
        }
    }

    /** Puts one label, cleaned to the label alphabet; a reserved key is prefixed; a duplicate, empty or excess label is dropped. */
    static void putLabel(
            ObjectNode labels, String rawKey, String rawValue, String from, String source, List<ObjectNode> dropped) {
        String key = BeadsImport.clean(rawKey);
        if (RESERVED.contains(key)) {
            key = BeadsImport.clean("src-" + key);
        }
        String value = BeadsImport.clean(rawValue);
        if (key.isEmpty() || value.isEmpty()) {
            drop(dropped, from, "labels", source, "label has no usable key or value");
        } else if (labels.has(key)) {
            drop(dropped, from, "labels", source, "duplicate label key " + key);
        } else if (labels.size() >= MAX_LABELS) {
            drop(dropped, from, "labels", source, "too many labels");
        } else {
            labels.put(key, value);
        }
    }

    /** The parent is {@code fields.parent}, else the epic link; a parent outside the input is dropped and listed. */
    private static void addParent(
            JsonNode f, String from, Set<String> keys, Fields fields, ObjectNode line, List<ObjectNode> dropped) {
        JsonNode parent = f.get("parent");
        String target = parent != null && parent.isObject() ? text(parent, "key") : refKey(f.get(fields.epicLink()));
        if (target.isEmpty() || target.equals(from)) {
            return;
        }
        if (keys.contains(target)) {
            line.put("parent", target);
        } else {
            drop(dropped, from, "parent", target, "target not in the input");
        }
    }

    /**
     * The issue links: {@code Blocks} (inward side) → {@code blockedBy}, {@code Relates} → {@code relatedTo}, and the outward
     * {@code Duplicate} target is returned for {@link #task} to decide. A link of any other type is dropped and listed.
     */
    private static String addLinks(
            JsonNode f, String from, Set<String> keys, ObjectNode line, List<ObjectNode> dropped) {
        Set<String> blockers = new LinkedHashSet<>();
        Set<String> related = new LinkedHashSet<>();
        String duplicateOf = null;
        for (JsonNode link : f.path("issuelinks")) {
            String type = text(link.path("type"), "name");
            JsonNode inward = link.get("inwardIssue");
            JsonNode outward = link.get("outwardIssue");
            switch (type) {
                case "Blocks" -> {
                    if (inward != null && inward.isObject()) {
                        blockers.add(text(inward, "key"));
                    }
                }
                case "Relates" -> {
                    if (inward != null && inward.isObject()) {
                        related.add(text(inward, "key"));
                    }
                    if (outward != null && outward.isObject()) {
                        related.add(text(outward, "key"));
                    }
                }
                case "Duplicate" -> {
                    if (outward != null && outward.isObject()) {
                        duplicateOf = text(outward, "key");
                    }
                }
                default -> drop(dropped, from, "issuelinks", type, "link type has no mapping");
            }
        }
        addReferences(line, "blockedBy", blockers, from, keys, dropped);
        addReferences(line, "relatedTo", related, from, keys, dropped);
        return duplicateOf;
    }

    static void addReferences(
            ObjectNode line,
            String field,
            Set<String> targets,
            String from,
            Set<String> keys,
            List<ObjectNode> dropped) {
        ArrayNode list = line.putArray(field);
        for (String target : targets) {
            if (target.isEmpty() || target.equals(from)) {
                continue;
            }
            if (keys.contains(target)) {
                list.add(target);
            } else {
                drop(dropped, from, field, target, "target not in the input");
            }
        }
        if (list.isEmpty()) {
            line.remove(field);
        }
    }

    /** Comments in order: id {@code <KEY>.comment-<n>}, with the author and date in the body. */
    private static List<JsonNode> comments(String taskId, JsonNode source) {
        List<JsonNode> out = new ArrayList<>();
        if (!source.isArray()) {
            return out;
        }
        int number = 0;
        for (JsonNode comment : source) {
            number++;
            String author = text(comment.path("author"), "displayName");
            String date = text(comment, "created");
            ObjectNode line = Json.mapper().createObjectNode();
            line.put("type", "comment");
            line.put("id", taskId + ".comment-" + number);
            line.put("task", taskId);
            line.put("kind", "comment");
            line.put(
                    "body",
                    "*Originally by " + (author.isEmpty() ? "unknown" : author)
                            + (date.isEmpty() ? "" : ", " + normalizeDate(date)) + "*\n\n"
                            + toText(comment.get("body")));
            line.putObject("labels");
            out.add(line);
        }
        return out;
    }

    /**
     * Converts a Jira description or comment body to Markdown. A plain string (wiki markup, as REST v2 writes it) is kept as is; an
     * Atlassian Document Format object is walked: blocks become paragraphs, headings, lists, code blocks, quotes and rules;
     * marks become emphasis, code and links.
     */
    static String toText(JsonNode body) {
        if (body == null || body.isNull() || body.isMissingNode()) {
            return "";
        }
        if (body.isString()) {
            return body.asString().strip();
        }
        StringBuilder out = new StringBuilder();
        adf(body, out);
        return out.toString().strip();
    }

    private static void adf(JsonNode node, StringBuilder out) {
        switch (text(node, "type")) {
            case "text" -> out.append(marked(node));
            case "hardBreak" -> out.append('\n');
            case "mention", "emoji" -> out.append(text(node.path("attrs"), "text"));
            case "inlineCard", "blockCard" -> out.append(text(node.path("attrs"), "url"));
            case "paragraph" -> {
                children(node, out);
                out.append("\n\n");
            }
            case "heading" -> {
                int level =
                        Math.max(1, Math.min(6, node.path("attrs").path("level").asInt(1)));
                out.append("#".repeat(level)).append(' ');
                children(node, out);
                out.append("\n\n");
            }
            case "codeBlock" -> {
                out.append("```\n");
                children(node, out);
                out.append("\n```\n\n");
            }
            case "blockquote" -> {
                StringBuilder inner = new StringBuilder();
                children(node, inner);
                for (String line : inner.toString().strip().split("\n")) {
                    out.append("> ").append(line).append('\n');
                }
                out.append('\n');
            }
            case "rule" -> out.append("---\n\n");
            case "bulletList" -> items(node, out, false);
            case "orderedList" -> items(node, out, true);
            default -> children(node, out);
        }
    }

    private static void items(JsonNode list, StringBuilder out, boolean ordered) {
        int number = 0;
        for (JsonNode item : list.path("content")) {
            number++;
            StringBuilder inner = new StringBuilder();
            children(item, inner);
            String marker = ordered ? number + ". " : "- ";
            // Further lines of the item (a nested list, a second paragraph) are indented under its text.
            String content = inner.toString().strip().replaceAll("\n(?!\n)", "\n" + " ".repeat(marker.length()));
            out.append(marker).append(content).append('\n');
        }
        out.append('\n');
    }

    private static void children(JsonNode node, StringBuilder out) {
        for (JsonNode child : node.path("content")) {
            adf(child, out);
        }
    }

    private static String marked(JsonNode node) {
        // Not text(): the spaces at the ends of a run separate it from the runs next to it.
        String raw = node.path("text").asString("");
        String value = raw.strip();
        if (value.isEmpty()) {
            return raw;
        }
        // Markdown emphasis cannot start or end with a space, so the marks wrap the stripped run only.
        String leading = raw.substring(0, raw.indexOf(value));
        String trailing = raw.substring(leading.length() + value.length());
        for (JsonNode mark : node.path("marks")) {
            value = switch (text(mark, "type")) {
                case "strong" -> "**" + value + "**";
                case "em" -> "*" + value + "*";
                case "code" -> "`" + value + "`";
                case "link" -> "[" + value + "](" + text(mark.path("attrs"), "href") + ")";
                default -> value;
            };
        }
        return leading + value + trailing;
    }

    /** The site base URL of an API self link ({@code https://site/rest/api/3/issue/1}), or empty. */
    static String siteOf(String self) {
        int at = self.indexOf("/rest/api/");
        return at < 0 ? "" : self.substring(0, at);
    }

    /** The key of an issue reference: an object with {@code key}, or a plain key string; empty otherwise. */
    private static String refKey(JsonNode node) {
        if (node == null) {
            return "";
        }
        return node.isObject() ? text(node, "key") : node.asString("").strip();
    }

    private static void putDate(ObjectNode target, String name, String value) {
        if (!value.isEmpty()) {
            target.put(name, normalizeDate(value));
        }
    }

    /** Jira writes {@code 2026-01-02T10:00:00.000+0000}; the server reads RFC 3339, which needs the colon in the offset. */
    static String normalizeDate(String value) {
        return OFFSET.matcher(value).replaceAll("$1:$2");
    }

    static int indexOfSeparator(String label) {
        int colon = label.indexOf(':');
        int equals = label.indexOf('=');
        if (colon < 0) {
            return equals;
        }
        return equals < 0 ? colon : Math.min(colon, equals);
    }

    static void drop(List<ObjectNode> dropped, String from, String field, String to, String reason) {
        dropped.add(Json.mapper()
                .createObjectNode()
                .put("from", from)
                .put("field", field)
                .put("to", to)
                .put("reason", reason));
    }

    static String singleLine(String value) {
        return value.replaceAll("\\s*[\\r\\n]+\\s*", " ").strip();
    }

    private static String text(JsonNode node, String name) {
        return node.path(name).asString("").strip();
    }
}
