package org.taskplan.cli.importer;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.taskplan.client.Json;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * Maps GitHub issues onto the canonical lines of the native import (PRD.md, Migration and import, GitHub column). The input
 * is a <em>bundle</em> per issue, one JSON object per line:
 *
 * <pre>{@code
 * {"issue": <REST issue>, "comments": [<REST comment>...], "blockedBy": [<REST issue>...]}
 * }</pre>
 *
 * {@code comments} and {@code blockedBy} are absent or empty when the issue has none. The bundles come from
 * {@link GitHubClient} or from a recorded file ({@code --input}), so this mapping runs without the network. The result goes
 * through {@link ImportCommand.Run} like the Beads importer.
 *
 * <p>Mapping decisions beyond the PRD table:
 * <ul>
 *   <li>Pull requests are not issues: their bundles are dropped and listed.
 *   <li>The origin label is {@code origin=github} and {@code origin-id=<owner>.<repo>.<number>}. The PRD's
 *       {@code origin=github:owner/repo#42} cannot be a label value ({@code :}, {@code /} and {@code #} are not allowed), so
 *       the key is split across the two labels. The {@code externalRef.key} keeps the PRD form {@code owner/repo#42}.
 *   <li>Source ids are the origin ids; a comment gets {@code <issue>.comment-<n>}, a second assignee gets the note
 *       {@code <issue>.assignees}.
 *   <li>{@code state_reason duplicate} needs a {@code duplicateOf} target, which the REST issue does not carry (the timeline
 *       does, and is not fetched), so it becomes {@code wontdo} with label {@code origin-reason=duplicate}.
 *   <li>A label {@code P0}..{@code P4} sets the priority, {@code size=XS}..{@code XL} sets the size, and {@code key:value} or
 *       {@code key=value} keep their pair; a bare label {@code t} becomes {@code t=true}. A label whose key is reserved is
 *       prefixed with {@code src-}. A milestone becomes {@code milestone=<title>}.
 *   <li>The issue type sets the kind (Epic, Bug, Feature or Story, Task or Sub-task, Chore). Without a type a {@code bug} or
 *       {@code feature} label does, otherwise {@code task}. Any other type name is dropped and listed.
 * </ul>
 */
public final class GitHubImport {

    /** Value of the label {@code origin} for GitHub imports. */
    public static final String ORIGIN = "github";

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

    private static final Set<String> KINDS = Set.of("bug", "feature", "task", "epic", "chore");

    private static final Map<String, String> ISSUE_TYPES = Map.of(
            "epic", "epic",
            "bug", "bug",
            "feature", "feature",
            "story", "feature",
            "task", "task",
            "sub-task", "task",
            "chore", "chore");

    /** Source labels kept per task; the origin labels and {@code assignee} fit in the 64 the server allows. */
    private static final int MAX_SOURCE_LABELS = 58;

    private static final int MAX_NAME_LENGTH = 63;

    private static final Pattern PRIORITY_LABEL = Pattern.compile("(?i)P([0-4])");

    private static final Pattern REPO = Pattern.compile("[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+");

    private GitHubImport() {}

    /**
     * One bundle per non-blank line; each must be a JSON object whose {@code issue} is an object with an integer
     * {@code number}.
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
            JsonNode issue = node.path("issue");
            if (!node.isObject() || !issue.isObject() || !issue.path("number").isIntegralNumber()) {
                throw new IllegalArgumentException(
                        "line " + number + ": a bundle needs an object field issue with a number");
            }
            out.add(node);
        }
        return out;
    }

    /**
     * Maps the bundles of one repository.
     *
     * @param repo {@code owner/repo}, as in the ids and the {@code externalRef} key
     * @throws IllegalArgumentException for a bad repo name, a duplicate issue or an id that cannot be a label value
     */
    public static BeadsImport.Converted convert(String repo, List<JsonNode> bundles) {
        if (!REPO.matcher(repo).matches()) {
            throw new IllegalArgumentException("repo must be owner/repo: " + repo);
        }
        List<ObjectNode> dropped = new ArrayList<>();
        Map<Integer, JsonNode> issues = new LinkedHashMap<>();
        for (JsonNode bundle : bundles) {
            JsonNode issue = bundle.get("issue");
            int number = issue.get("number").asInt();
            if (issue.has("pull_request")) {
                drop(dropped, ref(repo, number), "pull_request", "pull request", "pull requests are not imported");
                continue;
            }
            if (issues.put(number, bundle) != null) {
                throw new IllegalArgumentException("issue " + ref(repo, number) + " appears twice in the input");
            }
        }
        Map<Integer, String> ids = new LinkedHashMap<>();
        for (int number : issues.keySet()) {
            String id = sourceId(repo, number);
            if (!Jsonl.isLabelValue(id)) {
                throw new IllegalArgumentException("issue id '" + id + "' cannot be kept as the origin-id label value");
            }
            ids.put(number, id);
        }
        List<JsonNode> tasks = new ArrayList<>();
        List<JsonNode> comments = new ArrayList<>();
        for (Map.Entry<Integer, JsonNode> entry : issues.entrySet()) {
            JsonNode bundle = entry.getValue();
            tasks.add(task(repo, bundle, ids, dropped));
            comments.addAll(comments(ids.get(entry.getKey()), bundle.path("comments")));
            comments.addAll(assigneeNote(ids.get(entry.getKey()), bundle.get("issue"), dropped));
        }
        List<JsonNode> lines = new ArrayList<>(tasks);
        lines.addAll(comments);
        return new BeadsImport.Converted(lines, dropped);
    }

    /** The origin id of issue {@code number}: {@code owner.repo.number}, a valid label value. */
    static String sourceId(String repo, int number) {
        return repo.replace('/', '.') + "." + number;
    }

    private static ObjectNode task(String repo, JsonNode bundle, Map<Integer, String> ids, List<ObjectNode> dropped) {
        JsonNode issue = bundle.get("issue");
        int number = issue.get("number").asInt();
        String id = ids.get(number);
        String from = ref(repo, number);
        ObjectNode line = Json.mapper().createObjectNode();
        line.put("type", "task");
        line.put("id", id);
        line.put("title", singleLine(text(issue, "title")));
        line.put("spec", text(issue, "body").strip());
        line.put("preprompt", "");
        line.putArray("contextCommands");
        ObjectNode labels = line.putObject("labels");

        boolean closed = "closed".equals(text(issue, "state"));
        line.put("status", closed ? "completed" : "unstarted");

        line.put("kind", kind(issue, from, dropped));
        addSourceLabels(issue, line, labels, from, dropped);
        addMilestone(issue, labels, from, dropped);
        addAssignee(issue, labels);

        if (closed) {
            String reason = text(issue, "state_reason");
            line.put("closeReason", closeReasonOf(reason, labels));
            line.put("outputSummary", reason.isEmpty() ? "Closed on GitHub" : "Closed on GitHub as " + reason);
            line.putArray("outputFiles");
        }

        addParent(issue, ids, line, from, dropped);
        addBlockedBy(bundle, ids, line, from, dropped);

        ObjectNode externalRef = line.putObject("externalRef");
        externalRef.put("system", "github");
        externalRef.put("key", repo + "#" + number);
        putIfPresent(externalRef, "url", issue, "html_url");
        JsonNode author = issue.path("user");
        if (author.isObject() && !text(author, "login").isEmpty()) {
            externalRef.put("author", text(author, "login"));
        }
        putIfPresent(externalRef, "createdAt", issue, "created_at");
        putIfPresent(externalRef, "updatedAt", issue, "updated_at");
        return line;
    }

    /** The kind from the issue type, else a {@code bug} or {@code feature} label, else {@code task}. */
    private static String kind(JsonNode issue, String from, List<ObjectNode> dropped) {
        JsonNode type = issue.get("type");
        if (type != null && type.isObject() && !text(type, "name").isEmpty()) {
            String name = text(type, "name").toLowerCase(Locale.ROOT);
            String kind = ISSUE_TYPES.get(name);
            if (kind != null) {
                return kind;
            }
            drop(dropped, from, "type", name, "issue type has no kind mapping");
        }
        for (JsonNode label : issue.path("labels")) {
            String name = labelName(label);
            if ("bug".equalsIgnoreCase(name) || "feature".equalsIgnoreCase(name)) {
                return name.toLowerCase(Locale.ROOT);
            }
        }
        return "task";
    }

    /** Labels of the source: the priority and size labels set their fields, the others keep their pair. */
    private static void addSourceLabels(
            JsonNode issue, ObjectNode line, ObjectNode labels, String from, List<ObjectNode> dropped) {
        int kept = 0;
        for (JsonNode raw : issue.path("labels")) {
            String label = labelName(raw);
            if (label.isEmpty()) {
                continue;
            }
            Matcher priority = PRIORITY_LABEL.matcher(label);
            if (priority.matches() && !line.has("priority")) {
                line.put("priority", Integer.parseInt(priority.group(1)));
            }
            int cut = indexOfSeparator(label);
            String key = BeadsImport.clean(cut < 0 ? label : label.substring(0, cut));
            String value = cut < 0 ? "true" : BeadsImport.clean(label.substring(cut + 1));
            if (key.isEmpty()) {
                drop(dropped, from, "labels", label, "label has no usable key");
                continue;
            }
            if ("size".equals(key) && SIZES.contains(value.toUpperCase(Locale.ROOT))) {
                line.put("size", value.toUpperCase(Locale.ROOT));
                continue;
            }
            if (RESERVED.contains(key)) {
                key = BeadsImport.clean("src-" + key);
            }
            if (kept >= MAX_SOURCE_LABELS) {
                drop(dropped, from, "labels", label, "too many labels");
                continue;
            }
            if (labels.has(key)) {
                drop(dropped, from, "labels", label, "duplicate label key " + key);
            } else {
                labels.put(key, value);
                kept++;
            }
        }
    }

    private static void addMilestone(JsonNode issue, ObjectNode labels, String from, List<ObjectNode> dropped) {
        JsonNode milestone = issue.get("milestone");
        if (milestone == null
                || !milestone.isObject()
                || text(milestone, "title").isEmpty()) {
            return;
        }
        String title = BeadsImport.clean(text(milestone, "title"));
        if (title.isEmpty()) {
            drop(dropped, from, "milestone", text(milestone, "title"), "milestone title has no usable characters");
        } else if (labels.has("milestone")) {
            drop(dropped, from, "milestone", title, "duplicate label key milestone");
        } else {
            labels.put("milestone", title);
        }
    }

    /** The first assignee is the {@code assignee} label; the others go to the note of {@link #assigneeNote}. */
    private static void addAssignee(JsonNode issue, ObjectNode labels) {
        List<String> logins = assignees(issue);
        if (!logins.isEmpty() && !labels.has("assignee")) {
            labels.put("assignee", BeadsImport.clean(logins.get(0)));
        }
    }

    private static List<String> assignees(JsonNode issue) {
        List<String> logins = new ArrayList<>();
        for (JsonNode a : issue.path("assignees")) {
            String login = text(a, "login");
            if (!login.isEmpty()) {
                logins.add(login);
            }
        }
        return logins;
    }

    /** A note comment for the assignees after the first (the first is the label): none when there is only one. */
    private static List<JsonNode> assigneeNote(String taskId, JsonNode issue, List<ObjectNode> dropped) {
        List<String> logins = assignees(issue);
        List<JsonNode> out = new ArrayList<>();
        if (logins.size() <= 1) {
            return out;
        }
        String noteId = taskId + ".assignees";
        ObjectNode line = Json.mapper().createObjectNode();
        line.put("type", "comment");
        line.put("id", noteId);
        line.put("task", taskId);
        line.put("kind", "comment");
        line.put("body", "*Also assigned to: " + String.join(", ", logins.subList(1, logins.size())) + "*");
        line.putObject("labels");
        out.add(line);
        return out;
    }

    /** The PRD close mapping: completed or no reason is {@code done}, not planned is {@code wontdo}, duplicate is wontdo. */
    private static String closeReasonOf(String stateReason, ObjectNode labels) {
        return switch (stateReason) {
            case "not_planned" -> "wontdo";
            case "duplicate" -> {
                labels.put("origin-reason", "duplicate");
                yield "wontdo";
            }
            default -> "done";
        };
    }

    /** The parent is the issue named by {@code parent_issue_url}; a parent outside the input is dropped and listed. */
    private static void addParent(
            JsonNode issue, Map<Integer, String> ids, ObjectNode line, String from, List<ObjectNode> dropped) {
        String url = text(issue, "parent_issue_url");
        if (url.isEmpty()) {
            return;
        }
        int number = lastNumber(url);
        if (number < 0) {
            drop(dropped, from, "parent", url, "parent_issue_url has no issue number");
            return;
        }
        String target = ids.get(number);
        if (target == null) {
            drop(dropped, from, "parent", "#" + number, "target not in the input");
        } else if (!target.equals(line.get("id").asString())) {
            line.put("parent", target);
        }
    }

    /** Blockers: the issues that block this one and are in the input become {@code blockedBy}; the rest are dropped. */
    private static void addBlockedBy(
            JsonNode bundle, Map<Integer, String> ids, ObjectNode line, String from, List<ObjectNode> dropped) {
        ArrayNode list = line.putArray("blockedBy");
        for (JsonNode blocker : bundle.path("blockedBy")) {
            int number = blocker.path("number").asInt(-1);
            if (number < 0) {
                continue;
            }
            String target = ids.get(number);
            if (target == null) {
                drop(dropped, from, "blockedBy", "#" + number, "target not in the input");
            } else if (!target.equals(line.get("id").asString())) {
                list.add(target);
            }
        }
        if (list.isEmpty()) {
            line.remove("blockedBy");
        }
    }

    /** Comments in order: id {@code <issue>.comment-<n>}, with the author and date in the body. */
    private static List<JsonNode> comments(String taskId, JsonNode source) {
        List<JsonNode> out = new ArrayList<>();
        if (!source.isArray()) {
            return out;
        }
        int number = 0;
        for (JsonNode comment : source) {
            number++;
            String author = text(comment.path("user"), "login");
            String date = text(comment, "created_at");
            String body = text(comment, "body");
            ObjectNode line = Json.mapper().createObjectNode();
            line.put("type", "comment");
            line.put("id", taskId + ".comment-" + number);
            line.put("task", taskId);
            line.put("kind", "comment");
            line.put(
                    "body",
                    "*Originally by " + (author.isEmpty() ? "unknown" : author) + (date.isEmpty() ? "" : ", " + date)
                            + "*\n\n" + body);
            line.putObject("labels");
            out.add(line);
        }
        return out;
    }

    /** The number in the last path segment of an API URL, or -1. */
    static int lastNumber(String url) {
        String path = url.endsWith("/") ? url.substring(0, url.length() - 1) : url;
        int slash = path.lastIndexOf('/');
        try {
            return Integer.parseInt(path.substring(slash + 1));
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    private static String labelName(JsonNode label) {
        return label.isString() ? label.asString().strip() : text(label, "name");
    }

    private static int indexOfSeparator(String label) {
        int colon = label.indexOf(':');
        int equals = label.indexOf('=');
        if (colon < 0) {
            return equals;
        }
        return equals < 0 ? colon : Math.min(colon, equals);
    }

    private static String ref(String repo, int number) {
        return repo + "#" + number;
    }

    private static void drop(List<ObjectNode> dropped, String from, String field, String to, String reason) {
        dropped.add(Json.mapper()
                .createObjectNode()
                .put("from", from)
                .put("field", field)
                .put("to", to)
                .put("reason", reason));
    }

    private static void putIfPresent(ObjectNode target, String name, JsonNode source, String sourceName) {
        String value = text(source, sourceName);
        if (!value.isEmpty()) {
            target.put(name, value);
        }
    }

    private static String singleLine(String value) {
        return value.replaceAll("\\s*[\\r\\n]+\\s*", " ").strip();
    }

    private static String text(JsonNode node, String name) {
        JsonNode value = node.path(name);
        return value.isString() ? value.asString().strip() : "";
    }
}
