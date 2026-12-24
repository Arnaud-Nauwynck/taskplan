package org.taskplan.server.mcp;

import java.io.IOException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.DateTimeException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.IntUnaryOperator;
import org.taskplan.server.core.Selectors;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * The task shortcut tools of the MCP endpoint (PRD.md, "MCP interface", the shortcut rows of the tool table). Each tool is a
 * composition of REST calls, the same composition as the matching CLI command (PRD.md, Agent CLI), so the core has no task
 * endpoints: {@code claim_next} is the client loop of {@code next --claim}, run on the server.
 *
 * <p>The calls go through {@link Api}, which the controller binds to a loopback request carrying the caller's
 * {@code Authorization} header. Admission and RBAC therefore apply to every step exactly as they do to REST, and a refused
 * step ends the tool with its REST status and problem document.
 *
 * <p>Arguments use the canonical ids of the REST API (no short forms). {@code plan} defaults to the configured default plan.
 */
final class McpShortcuts {

    /** Media type of the merge-patch bodies of PATCH operations. */
    static final String MERGE_PATCH = "application/merge-patch+json";

    /** Media type of the JSON bodies of POST operations. */
    static final String JSON_TYPE = "application/json";

    /** Candidates tried per round of {@code claim_next} when {@code candidates} is not given (as in the CLI). */
    static final int DEFAULT_CANDIDATES = 5;

    /** Page size of the server when a list names none: what {@code list_ready} without {@code limit} fills. */
    private static final int DEFAULT_PAGE_SIZE = 100;

    /** Largest page the server serves; {@code claim_next} reads past runner tasks with it, as it needs no token. */
    private static final int MAX_PAGE_SIZE = 500;

    /** Lists read by {@code claim_next}: the first, and one re-list after every candidate of the first round lost. */
    static final int MAX_ROUNDS = 2;

    /** Attempts of {@code update_task} when its own read of the task is outdated by the time of the PATCH. */
    static final int MAX_UPDATE_ATTEMPTS = 10;

    private static final JsonMapper JSON = JsonMapper.shared();
    private static final String TASK = "task";
    private static final String COMMENT = "comment";
    private static final String LEASE = "lease";
    private static final String READY = "ready=true";
    private static final String SORT = "priority,createdTime";
    private static final Set<String> REASONS = Set.of("done", "wontdo", "duplicate");
    private static final Set<String> CLOSED = Set.of("completed", "canceled");

    /** One REST call, made with the caller's credentials. {@code query} values that are null are left out. */
    @FunctionalInterface
    interface Api {
        Reply send(
                String method,
                String path,
                Map<String, String> query,
                String contentType,
                String body,
                Map<String, String> headers)
                throws IOException, InterruptedException;
    }

    /** The answer of one REST call: its status, its body as text, and the body parsed (a string node when not JSON). */
    record Reply(int status, String text, JsonNode body) {

        boolean ok() {
            return status / 100 == 2;
        }

        static Reply json(int status, JsonNode body) {
            return new Reply(status, JSON.writeValueAsString(body), body);
        }
    }

    /** The work of one shortcut. An {@link IllegalArgumentException} is an invalid argument (a tool error with status 400). */
    @FunctionalInterface
    interface Handler {
        Reply run(Api api, ObjectNode args) throws IOException, InterruptedException;
    }

    /** One shortcut tool: its name, description, input schema and handler. */
    record Shortcut(String name, String description, ObjectNode inputSchema, Handler handler) {}

    private final String defaultPlan;
    private final List<Shortcut> shortcuts;

    McpShortcuts(String defaultPlan) {
        this.defaultPlan = defaultPlan;
        this.shortcuts = List.of(
                new Shortcut(
                        "create_task",
                        "Create a task. The arguments other than plan are the task's fields (title is required).",
                        schema().plan()
                                .string("title", "Task title.", true)
                                .string("spec", "Task specification (Markdown); empty when absent.", false)
                                .string("kind", "Task kind.", false)
                                .integer("priority", "Priority, lower is first.", false)
                                .strings("blockedBy", "Ids of the tasks this one is blocked by.", false)
                                .string("parent", "Parent task id.", false)
                                .object("labels", "Labels as a k=v object.", false)
                                .build(),
                        this::createTask),
                new Shortcut(
                        "update_task",
                        "Update a task: merge-patch fields, labels, blockedBy edits, and/or add a comment or context.",
                        schema().plan()
                                .id()
                                .object("fields", "Fields to merge-patch (dotted names are not split).", false)
                                .object("labels", "Labels to set, as a k=v object.", false)
                                .strings("addBlockedBy", "Task ids to add to blockedBy.", false)
                                .strings("removeBlockedBy", "Task ids to remove from blockedBy.", false)
                                .integer("version", "Apply the field changes only if the version still matches.", false)
                                .string("comment", "A comment to add after the update.", false)
                                .string("context", "Context to append after the update.", false)
                                .build(),
                        this::updateTask),
                new Shortcut(
                        "add_comment",
                        "Add a comment to a task.",
                        schema().plan()
                                .id()
                                .string("text", "Comment body (Markdown).", true)
                                .build(),
                        (api, args) -> addText(api, args, "comment")),
                new Shortcut(
                        "add_context",
                        "Append context to a task (kind context), read by the tasks that depend on it.",
                        schema().plan()
                                .id()
                                .string("text", "Context body (Markdown).", true)
                                .build(),
                        (api, args) -> addText(api, args, "context")),
                new Shortcut(
                        "close_task",
                        "Close a task with its outputs (status completed, or canceled); releases the caller's claim and "
                                + "reports the tasks this close unblocked.",
                        schema().plan()
                                .id()
                                .string("reason", "done, wontdo or duplicate.", true)
                                .string("summary", "Output summary (Markdown).", true)
                                .strings("files", "Repo-relative paths of the output files.", false)
                                .string("duplicateOf", "The task this one duplicates (with reason duplicate).", false)
                                .bool("canceled", "Set status canceled even for reason done.", false)
                                .string("comment", "A comment to add after closing.", false)
                                .build(),
                        this::closeTask),
                new Shortcut(
                        "get_task",
                        "Get a task with its comments and its lease (lease is null when the task is not claimed).",
                        schema().plan().id().build(),
                        this::getTask),
                new Shortcut(
                        "get_task_context",
                        "Outputs of the preceding tasks of a task (its context).",
                        schema().plan()
                                .id()
                                .string("depth", "How many predecessor levels: a number or all (default all).", false)
                                .bool("parents", "Also include the parent chain.", false)
                                .string("status", "completed or all (default completed).", false)
                                .integer("maxChars", "Shorten the summaries to fit this many characters.", false)
                                .build(),
                        this::getTaskContext),
                new Shortcut(
                        "claim_task",
                        "Claim a task: create its lease, then set status started. The lease holder is the caller.",
                        schema().plan()
                                .id()
                                .string("agent", "Agent name, recorded on the lease.", false)
                                .string("ttl", "Lease lifetime: 30m, 2h, 90s, 1d or an ISO 8601 duration.", false)
                                .build(),
                        this::claimTask),
                new Shortcut(
                        "unclaim_task",
                        "Release a claim: set status unstarted, then delete the caller's lease.",
                        schema().plan().id().build(),
                        this::unclaimTask),
                new Shortcut(
                        "list_ready",
                        "List the ready tasks, by priority then age (runner tasks, with a workspaceSelector, are left out).",
                        schema().plan()
                                .labels()
                                .string("kind", "Only tasks of this kind.", false)
                                .integer("limit", "Page size.", false)
                                .build(),
                        this::listReady),
                new Shortcut(
                        "claim_next",
                        "Claim one of the ready tasks: list the first candidates, shuffle them, and lease each in turn "
                                + "until one succeeds. Returns {\"claimed\": null} when nothing could be claimed.",
                        schema().plan()
                                .labels()
                                .string("kind", "Only tasks of this kind.", false)
                                .integer("candidates", "Candidates tried per round (default 5).", false)
                                .string("agent", "Agent name, recorded on the lease.", false)
                                .string("ttl", "Lease lifetime: 30m, 2h, 90s, 1d or an ISO 8601 duration.", false)
                                .build(),
                        this::claimNext),
                new Shortcut(
                        "search_tasks",
                        "Full-text search of the tasks (every word must occur in the title, description or labels).",
                        schema().plan()
                                .string("q", "Search terms.", true)
                                .labels()
                                .string("kind", "Only tasks of this kind.", false)
                                .integer("limit", "Page size.", false)
                                .build(),
                        this::searchTasks),
                new Shortcut(
                        "get_graph",
                        "Nodes and edges of a plan subtree, or of the neighbourhood of one task.",
                        schema().plan()
                                .string("root", "Root task id; the whole plan when absent.", false)
                                .string("depth", "How many levels around the root.", false)
                                .string("direction", "Edge direction around the root.", false)
                                .string("include", "What to include.", false)
                                .build(),
                        this::getGraph));
    }

    /** Every shortcut, in the order of the tool table. */
    List<Shortcut> all() {
        return shortcuts;
    }

    /** The shortcut called {@code name}, if any. */
    Optional<Shortcut> find(String name) {
        return shortcuts.stream()
                .filter(shortcut -> shortcut.name().equals(name))
                .findFirst();
    }

    // Handlers. Each one reads its arguments and makes the REST calls of its CLI counterpart, in the same order.

    private Reply createTask(Api api, ObjectNode args) throws IOException, InterruptedException {
        ObjectNode body = args.deepCopy();
        body.remove("plan");
        if (str(args, "title") == null) {
            throw missing("title");
        }
        if (!body.has("spec")) {
            body.put("spec", "");
        }
        return api.send("POST", path(plan(args), TASK, null), null, JSON_TYPE, JSON.writeValueAsString(body), Map.of());
    }

    private Reply updateTask(Api api, ObjectNode args) throws IOException, InterruptedException {
        String plan = plan(args);
        String id = requireString(args, "id");
        String comment = str(args, "comment");
        String context = str(args, "context");
        if (comment != null && context != null) {
            throw new IllegalArgumentException("give comment or context, not both");
        }
        List<String> add = strings(args, "addBlockedBy");
        List<String> remove = strings(args, "removeBlockedBy");
        ObjectNode patch = args.path("fields").isObject()
                ? (ObjectNode) args.path("fields").deepCopy()
                : JSON.createObjectNode();
        if (args.path("labels").isObject()) {
            ObjectNode labels = objectAt(patch, "labels");
            for (Map.Entry<String, JsonNode> label : args.path("labels").properties()) {
                labels.set(label.getKey(), label.getValue());
            }
        }
        if (patch.has("blockedBy") && (!add.isEmpty() || !remove.isEmpty())) {
            throw new IllegalArgumentException("fields.blockedBy conflicts with addBlockedBy / removeBlockedBy");
        }
        String version = str(args, "version");

        Reply result = null;
        if (!patch.isEmpty() || !add.isEmpty() || !remove.isEmpty()) {
            PlanReply patched = patchTask(api, plan, id, patch, add, remove, version);
            plan = patched.plan();
            result = patched.reply();
            if (!result.ok()) {
                return result;
            }
        }
        String text = comment != null ? comment : context;
        if (text != null) {
            Reply created = createComment(api, plan, id, comment != null ? "comment" : "context", text);
            if (!created.ok()) {
                return created;
            }
            if (result == null) {
                result = created;
            }
        }
        if (result == null) {
            throw new IllegalArgumentException(
                    "nothing to update: give fields, labels, addBlockedBy, removeBlockedBy, comment or context");
        }
        return result;
    }

    /**
     * The PATCH of {@code update_task}. A {@code blockedBy} edit reads the task first and, without a {@code version} of the
     * caller, sends the version it read, so a concurrent change of the list is not overwritten. Other writers (such as the
     * ready operator's labels) may bump that version before the PATCH arrives: the caller asked for no precondition, so the
     * task is read and the list computed again.
     */
    private static PlanReply patchTask(
            Api api, String plan, String id, ObjectNode patch, List<String> add, List<String> remove, String version)
            throws IOException, InterruptedException {
        String path = path(plan, TASK, id);
        boolean editsBlockedBy = !add.isEmpty() || !remove.isEmpty();
        for (int attempt = 1; ; attempt++) {
            String expected = version;
            if (editsBlockedBy) {
                Reply current = api.send("GET", path, null, null, null, Map.of());
                if (!current.ok()) {
                    return new PlanReply(plan, current);
                }
                Set<String> ids = new LinkedHashSet<>();
                current.body().path("blockedBy").forEach(node -> ids.add(node.asString()));
                ids.addAll(add);
                ids.removeAll(remove);
                ArrayNode blockedBy = patch.putArray("blockedBy");
                ids.forEach(blockedBy::add);
                if (expected == null && current.body().path("version").isIntegralNumber()) {
                    expected = current.body().path("version").asString();
                }
            }
            Map<String, String> headers = expected == null ? Map.of() : Map.of("If-Match", "\"" + expected + "\"");
            String body = JSON.writeValueAsString(patch);
            PlanReply patched = onOwningPlan(
                    plan, owner -> api.send("PATCH", path(owner, TASK, id), null, MERGE_PATCH, body, headers));
            boolean outdatedRead = editsBlockedBy
                    && version == null
                    && patched.reply().status() == 409
                    && "version_conflict"
                            .equals(patched.reply().body().path("code").asString(""));
            if (!outdatedRead || attempt >= MAX_UPDATE_ATTEMPTS) {
                return patched;
            }
        }
    }

    private Reply addText(Api api, ObjectNode args, String kind) throws IOException, InterruptedException {
        return createComment(api, plan(args), requireString(args, "id"), kind, requireString(args, "text"));
    }

    private Reply closeTask(Api api, ObjectNode args) throws IOException, InterruptedException {
        String plan = plan(args);
        String id = requireString(args, "id");
        String reason = requireString(args, "reason");
        if (!REASONS.contains(reason)) {
            throw new IllegalArgumentException("reason must be done, wontdo or duplicate");
        }
        String summary = requireString(args, "summary");
        String duplicateOf = str(args, "duplicateOf");
        if ("duplicate".equals(reason) && duplicateOf == null) {
            throw new IllegalArgumentException("reason duplicate needs duplicateOf");
        }
        if (duplicateOf != null && !"duplicate".equals(reason)) {
            throw new IllegalArgumentException("duplicateOf is only valid with reason duplicate");
        }
        boolean cancel = args.path("canceled").asBoolean(false) || !"done".equals(reason);
        ObjectNode patch = JSON.createObjectNode();
        patch.put("status", cancel ? "canceled" : "completed");
        patch.put("closeReason", reason);
        patch.put("outputSummary", summary);
        ArrayNode files = patch.putArray("outputFiles");
        new TreeSet<>(strings(args, "files")).forEach(files::add);
        if (duplicateOf != null) {
            patch.put("duplicateOf", duplicateOf);
        }
        String body = JSON.writeValueAsString(patch);
        PlanReply closed = onOwningPlan(
                plan, owner -> api.send("PATCH", path(owner, TASK, id), null, MERGE_PATCH, body, Map.of()));
        Reply patched = closed.reply();
        if (!patched.ok()) {
            return patched;
        }
        String comment = str(args, "comment");
        if (comment != null) {
            Reply created = createComment(api, closed.plan(), id, "comment", comment);
            if (!created.ok()) {
                return created;
            }
        }
        Reply lease = api.send("DELETE", path(closed.plan(), LEASE, id), null, null, null, Map.of());
        if (!lease.ok() && lease.status() != 404) {
            return lease;
        }
        Reply unblocked = newlyUnblocked(api, plan, id);
        if (!unblocked.ok()) {
            return unblocked;
        }
        ObjectNode out = JSON.createObjectNode();
        out.set("task", patched.body());
        ArrayNode ids = out.putArray("newlyUnblocked");
        unblocked.body().path("items").forEach(node -> ids.add(node.asString()));
        return Reply.json(patched.status(), out);
    }

    private Reply getTask(Api api, ObjectNode args) throws IOException, InterruptedException {
        String plan = plan(args);
        String id = requireString(args, "id");
        Reply task = api.send("GET", path(plan, TASK, id), null, null, null, Map.of());
        if (!task.ok()) {
            return task;
        }
        Reply comments = listAll(api, path(plan, COMMENT, null), Map.of("labelSelector", "task=" + id));
        if (!comments.ok()) {
            return comments;
        }
        Reply lease = api.send("GET", path(plan, LEASE, id), null, null, null, Map.of());
        ObjectNode out = JSON.createObjectNode();
        out.set("task", task.body());
        out.set("comments", comments.body().path("items"));
        if (lease.status() == 404) {
            out.putNull("lease");
        } else if (lease.ok()) {
            out.set("lease", lease.body());
        } else {
            return lease;
        }
        return Reply.json(200, out);
    }

    private Reply getTaskContext(Api api, ObjectNode args) throws IOException, InterruptedException {
        Map<String, String> query = new LinkedHashMap<>();
        query.put("depth", str(args, "depth"));
        query.put("parents", args.path("parents").asBoolean(false) ? "true" : null);
        query.put("status", str(args, "status"));
        query.put("maxChars", args.has("maxChars") ? args.get("maxChars").asString() : null);
        return api.send(
                "GET", path(plan(args), TASK, requireString(args, "id")) + "/context", query, null, null, Map.of());
    }

    private Reply claimTask(Api api, ObjectNode args) throws IOException, InterruptedException {
        return claim(api, plan(args), requireString(args, "id"), str(args, "agent"), isoTtl(args));
    }

    /**
     * {@code claim_task} in {@code plan}. The lease of an inherited task is refused with 409 {@code inherited_object}, as it
     * belongs in the plan that owns the task, so the claim is made again there.
     */
    private static Reply claim(Api api, String plan, String id, String agent, String isoTtl)
            throws IOException, InterruptedException {
        Reply lease = createLease(api, plan, id, agent, isoTtl);
        String owner = owningPlan(lease);
        if (owner != null) {
            return claim(api, owner, id, agent, isoTtl);
        }
        if (lease.status() == 409) {
            Reply current = api.send("GET", path(plan, LEASE, id), null, null, null, Map.of());
            if (!current.ok() || !(lease.body() instanceof ObjectNode problem)) {
                return lease;
            }
            ObjectNode withHolder = problem.deepCopy();
            withHolder.set("lease", current.body());
            return Reply.json(409, withHolder);
        }
        if (!lease.ok()) {
            return lease;
        }
        Reply started = patchStatus(api, plan, id, "started");
        if (!started.ok()) {
            api.send("DELETE", path(plan, LEASE, id), null, null, null, Map.of());
            return started;
        }
        return lease;
    }

    private Reply unclaimTask(Api api, ObjectNode args) throws IOException, InterruptedException {
        String plan = plan(args);
        String id = requireString(args, "id");
        PlanReply unstarted = onOwningPlan(plan, owner -> patchStatus(api, owner, id, "unstarted"));
        Reply patched = unstarted.reply();
        if (!patched.ok()) {
            return patched;
        }
        Reply lease = api.send("DELETE", path(unstarted.plan(), LEASE, id), null, null, null, Map.of());
        if (!lease.ok() && lease.status() != 404) {
            return lease;
        }
        return patched;
    }

    private Reply listReady(Api api, ObjectNode args) throws IOException, InterruptedException {
        Integer limit = intArg(args, "limit");
        int wanted = limit == null ? DEFAULT_PAGE_SIZE : limit;
        return readyList(api, plan(args), labelSelector(args), str(args, "kind"), limit, wanted, n -> n, Set.of());
    }

    private Reply searchTasks(Api api, ObjectNode args) throws IOException, InterruptedException {
        Map<String, String> query = new LinkedHashMap<>();
        query.put("q", requireString(args, "q"));
        List<String> pairs = labelPairs(args);
        query.put("labelSelector", pairs.isEmpty() ? null : String.join(",", pairs));
        String kind = str(args, "kind");
        query.put("fieldSelector", kind == null ? null : "kind=" + Selectors.quote(kind));
        query.put("limit", args.has("limit") ? args.get("limit").asString() : null);
        return api.send("GET", path(plan(args), TASK, null), query, null, null, Map.of());
    }

    private Reply getGraph(Api api, ObjectNode args) throws IOException, InterruptedException {
        Map<String, String> query = new LinkedHashMap<>();
        query.put("root", str(args, "root"));
        query.put("depth", str(args, "depth"));
        query.put("direction", str(args, "direction"));
        query.put("include", str(args, "include"));
        return api.send("GET", path(plan(args), "graph", null), query, null, null, Map.of());
    }

    private Reply claimNext(Api api, ObjectNode args) throws IOException, InterruptedException {
        String plan = plan(args);
        String labelSelector = labelSelector(args);
        String kind = str(args, "kind");
        Integer requested = intArg(args, "candidates");
        int candidates = requested == null ? DEFAULT_CANDIDATES : requested;
        if (candidates < 1) {
            throw new IllegalArgumentException("candidates must be at least 1");
        }
        String agent = str(args, "agent");
        String ttl = isoTtl(args);
        Set<String> attempted = new HashSet<>();
        for (int round = 0; round < MAX_ROUNDS; round++) {
            Reply listed = readyList(
                    api, plan, labelSelector, kind, candidates, candidates, missing -> MAX_PAGE_SIZE, attempted);
            if (!listed.ok()) {
                return listed;
            }
            List<JsonNode> fresh = new ArrayList<>();
            for (JsonNode task : listed.body().path("items")) {
                fresh.add(task);
            }
            if (fresh.isEmpty()) {
                break;
            }
            List<JsonNode> first = fresh.subList(0, Math.min(candidates, fresh.size()));
            Collections.shuffle(first, ThreadLocalRandom.current());
            for (JsonNode task : first) {
                String taskId = task.path("id").asString();
                attempted.add(taskId);
                // an inherited task is leased and patched in the plan that owns it
                String owner = task.path("plan").asString(plan);
                Reply claimed = tryClaim(api, owner, taskId, agent, ttl);
                // a role in a sub-plan may not reach an ancestor's tasks: go on with the other candidates
                boolean forbiddenInherited = claimed.status() == 403 && !owner.equals(plan);
                if (claimed.ok() || !lostRace(claimed.status()) && !forbiddenInherited) {
                    return claimed;
                }
            }
        }
        ObjectNode none = JSON.createObjectNode();
        none.putNull("claimed");
        return Reply.json(200, none);
    }

    // Helpers shared by the handlers.

    /** A reply, and the plan that the request which got it addressed. */
    private record PlanReply(String plan, Reply reply) {}

    /** A write addressed to a plan. */
    @FunctionalInterface
    private interface PlanWrite {
        Reply send(String plan) throws IOException, InterruptedException;
    }

    /**
     * Sends a write through {@code plan}; when it is refused because the object is inherited from an ancestor plan (409
     * {@code inherited_object}), sends it again through the owning plan the problem names (as in the CLI).
     */
    private static PlanReply onOwningPlan(String plan, PlanWrite write) throws IOException, InterruptedException {
        Reply reply = write.send(plan);
        String owner = owningPlan(reply);
        return owner == null ? new PlanReply(plan, reply) : new PlanReply(owner, write.send(owner));
    }

    /** The {@code owningPlan} of a 409 {@code inherited_object} problem; null for any other reply. */
    private static String owningPlan(Reply reply) {
        return reply.status() == 409
                        && "inherited_object".equals(reply.body().path("code").asString(""))
                ? reply.body().path("owningPlan").asString(null)
                : null;
    }

    /** Creates the lease of one candidate, then marks it started; releases the lease when the status change fails. */
    private static Reply tryClaim(Api api, String plan, String taskId, String agent, String ttl)
            throws IOException, InterruptedException {
        Reply lease = createLease(api, plan, taskId, agent, ttl);
        if (!lease.ok()) {
            return lease;
        }
        Reply started = patchStatus(api, plan, taskId, "started");
        if (!started.ok()) {
            api.send("DELETE", path(plan, LEASE, taskId), null, null, null, Map.of());
        }
        return started;
    }

    private static Reply createLease(Api api, String plan, String taskId, String agent, String isoTtl)
            throws IOException, InterruptedException {
        ObjectNode body = JSON.createObjectNode();
        body.put("id", taskId);
        body.put("resourceType", TASK);
        if (agent != null) {
            body.put("agent", agent);
        }
        if (isoTtl != null) {
            body.put("ttl", isoTtl);
        }
        return api.send("POST", path(plan, LEASE, null), null, JSON_TYPE, JSON.writeValueAsString(body), Map.of());
    }

    private static Reply patchStatus(Api api, String plan, String taskId, String status)
            throws IOException, InterruptedException {
        ObjectNode patch = JSON.createObjectNode().put("status", status);
        return api.send("PATCH", path(plan, TASK, taskId), null, MERGE_PATCH, JSON.writeValueAsString(patch), Map.of());
    }

    private static Reply createComment(Api api, String plan, String taskId, String kind, String text)
            throws IOException, InterruptedException {
        ObjectNode body = JSON.createObjectNode();
        body.put("task", taskId);
        body.put("kind", kind);
        body.put("body", text);
        return api.send("POST", path(plan, COMMENT, null), null, JSON_TYPE, JSON.writeValueAsString(body), Map.of());
    }

    /**
     * The ready tasks of a plan, sorted, without the runner tasks and the tasks in {@code skip}. Further pages are read
     * until {@code wanted} tasks are kept or the list ends. The first page has {@code pageLimit} items (null: the server
     * default); {@code nextLimit} gives the size of a further page from the number of tasks still missing (asking for the
     * missing number only keeps the returned {@code continue} token exact). The result is the last page with the kept tasks
     * as its items.
     */
    private static Reply readyList(
            Api api,
            String plan,
            String labelSelector,
            String kind,
            Integer pageLimit,
            int wanted,
            IntUnaryOperator nextLimit,
            Set<String> skip)
            throws IOException, InterruptedException {
        Map<String, String> query = new LinkedHashMap<>();
        query.put("labelSelector", labelSelector);
        query.put("fieldSelector", kind == null ? null : "kind=" + Selectors.quote(kind));
        query.put("sort", SORT);
        query.put("limit", pageLimit == null ? null : pageLimit.toString());
        ArrayNode kept = JSON.createArrayNode();
        while (true) {
            Reply listed = api.send("GET", path(plan, TASK, null), query, null, null, Map.of());
            if (!listed.ok()) {
                return listed;
            }
            for (JsonNode task : listed.body().path("items")) {
                JsonNode workspace = task.path("workspaceSelector");
                boolean runnerTask = !workspace.isMissingNode() && !workspace.isNull() && !workspace.isEmpty();
                if (!runnerTask && !skip.contains(task.path("id").asString())) {
                    kept.add(task);
                }
            }
            JsonNode next = listed.body().path("continue");
            if (kept.size() >= wanted || !next.isString()) {
                ObjectNode page =
                        listed.body() instanceof ObjectNode object ? object.deepCopy() : JSON.createObjectNode();
                page.set("items", kept);
                return Reply.json(200, page);
            }
            query.put("continue", next.asString());
            query.put("limit", Integer.toString(nextLimit.applyAsInt(wanted - kept.size())));
        }
    }

    /** The ids of the tasks that closing {@code closedId} unblocked, as {@code {"items": [ids]}}. */
    private static Reply newlyUnblocked(Api api, String plan, String closedId)
            throws IOException, InterruptedException {
        String taskPath = path(plan, TASK, null);
        Reply dependants = listAll(api, taskPath, Map.of("fieldSelector", "blockedBy=" + closedId));
        if (!dependants.ok()) {
            return dependants;
        }
        JsonNode dependantItems = dependants.body().path("items");
        ObjectNode out = JSON.createObjectNode();
        ArrayNode ids = out.putArray("items");
        if (!dependantItems.isEmpty()) {
            Reply all = listAll(api, taskPath, Map.of());
            if (!all.ok()) {
                return all;
            }
            unblockedBy(closedId, dependantItems, all.body().path("items")).forEach(ids::add);
        }
        return Reply.json(200, out);
    }

    /**
     * The sorted ids of {@code dependants} that {@code closedId} unblocked, given all the plan's tasks: a dependant already
     * closed is skipped, and any other blocker must be {@code completed}.
     */
    static List<String> unblockedBy(String closedId, JsonNode dependants, JsonNode allTasks) {
        Map<String, String> statusById = new java.util.HashMap<>();
        for (JsonNode task : allTasks) {
            statusById.put(task.path("id").asString(), task.path("status").asString());
        }
        TreeSet<String> unblocked = new TreeSet<>();
        for (JsonNode dependant : dependants) {
            String dependantId = dependant.path("id").asString();
            if (dependantId.equals(closedId)
                    || CLOSED.contains(dependant.path("status").asString())) {
                continue;
            }
            boolean allDone = true;
            for (JsonNode blocker : dependant.path("blockedBy")) {
                String blockerId = blocker.asString();
                if (!blockerId.equals(closedId) && !"completed".equals(statusById.get(blockerId))) {
                    allDone = false;
                    break;
                }
            }
            if (allDone) {
                unblocked.add(dependantId);
            }
        }
        return List.copyOf(unblocked);
    }

    /** Reads every page of a list; the result is {@code {"items": [...]}}. */
    private static Reply listAll(Api api, String path, Map<String, String> params)
            throws IOException, InterruptedException {
        Map<String, String> query = new LinkedHashMap<>(params);
        ArrayNode items = JSON.createArrayNode();
        while (true) {
            Reply page = api.send("GET", path, query, null, null, Map.of());
            if (!page.ok()) {
                return page;
            }
            page.body().path("items").forEach(items::add);
            JsonNode next = page.body().path("continue");
            if (next.isNull() || next.isMissingNode()) {
                break;
            }
            query.put("continue", next.asString());
        }
        ObjectNode out = JSON.createObjectNode();
        out.set("items", items);
        return Reply.json(200, out);
    }

    private static boolean lostRace(int status) {
        return status == 409 || status == 404;
    }

    private String plan(JsonNode args) {
        String plan = str(args, "plan");
        return plan == null ? defaultPlan : plan;
    }

    /** {@code ready=true} followed by the {@code labels} pairs, the selector of the ready tasks. */
    private static String labelSelector(JsonNode args) {
        List<String> parts = new ArrayList<>();
        parts.add(READY);
        parts.addAll(labelPairs(args));
        return String.join(",", parts);
    }

    /** The {@code labels} argument as {@code k=v} pairs: an object, or a list of {@code k=v} strings. */
    private static List<String> labelPairs(JsonNode args) {
        List<String> pairs = new ArrayList<>();
        JsonNode labels = args.path("labels");
        if (labels.isObject()) {
            for (Map.Entry<String, JsonNode> label : labels.properties()) {
                pairs.add(label.getKey() + "=" + label.getValue().asString());
            }
        } else {
            for (String label : strings(args, "labels")) {
                int eq = label.indexOf('=');
                if (eq <= 0) {
                    throw new IllegalArgumentException("labels must be k=v: " + label);
                }
                pairs.add(label.strip());
            }
        }
        return pairs;
    }

    /** The {@code ttl} argument as an ISO 8601 duration, or null when absent. */
    private static String isoTtl(JsonNode args) {
        String ttl = str(args, "ttl");
        return ttl == null ? null : isoDuration(ttl);
    }

    /** {@code <n>s|m|h|d} or an ISO 8601 duration starting with {@code P}; the result must be positive. */
    static String isoDuration(String value) {
        String v = value.strip();
        try {
            Duration duration;
            if (v.matches("(?i)\\d+[smhd]")) {
                long amount = Long.parseLong(v.substring(0, v.length() - 1));
                duration = switch (Character.toLowerCase(v.charAt(v.length() - 1))) {
                    case 's' -> Duration.ofSeconds(amount);
                    case 'm' -> Duration.ofMinutes(amount);
                    case 'h' -> Duration.ofHours(amount);
                    default -> Duration.ofDays(amount);
                };
            } else if (v.regionMatches(true, 0, "P", 0, 1)) {
                duration = Duration.parse(v);
            } else {
                throw new IllegalArgumentException("ttl must be like 30m, 2h, 1d or an ISO 8601 duration: " + value);
            }
            if (duration.isZero() || duration.isNegative()) {
                throw new IllegalArgumentException("ttl must be positive: " + value);
            }
            return duration.toString();
        } catch (ArithmeticException | DateTimeException | NumberFormatException e) {
            throw new IllegalArgumentException("ttl is not a valid duration: " + value, e);
        }
    }

    /** The integer argument {@code name}, or null when absent. */
    private static Integer intArg(JsonNode args, String name) {
        JsonNode value = args.path(name);
        if (value.isMissingNode() || value.isNull()) {
            return null;
        }
        if (value.isIntegralNumber()) {
            return value.asInt();
        }
        try {
            return Integer.parseInt(value.asString().strip());
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException(name + " must be an integer");
        }
    }

    /** The string argument {@code name}, or null when absent or null. */
    static String str(JsonNode args, String name) {
        JsonNode value = args.path(name);
        return value.isMissingNode() || value.isNull() ? null : value.asString();
    }

    private static String requireString(JsonNode args, String name) {
        String value = str(args, name);
        if (value == null || value.isBlank()) {
            throw missing(name);
        }
        return value.strip();
    }

    /** The string-list argument {@code name}: an array of strings, or one string; empty when absent. */
    private static List<String> strings(JsonNode args, String name) {
        JsonNode value = args.path(name);
        List<String> out = new ArrayList<>();
        if (value.isArray()) {
            for (JsonNode element : value) {
                out.add(element.asString());
            }
        } else if (value.isString()) {
            out.add(value.asString());
        }
        return out;
    }

    private static ObjectNode objectAt(ObjectNode parent, String name) {
        JsonNode existing = parent.get(name);
        if (existing == null) {
            return parent.putObject(name);
        }
        if (existing instanceof ObjectNode object) {
            return object;
        }
        throw new IllegalArgumentException(name + " conflicts with a non-object value");
    }

    private static IllegalArgumentException missing(String name) {
        return new IllegalArgumentException("missing argument: " + name);
    }

    /** Percent-encodes one path segment. */
    static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20");
    }

    /** The path below {@code /api/v1} of a plan's type, or of one of its resources when {@code id} is given. */
    static String path(String plan, String type, String id) {
        return "/plans/" + encode(plan) + "/" + type + (id == null ? "" : "/" + encode(id));
    }

    static Schema schema() {
        return new Schema();
    }

    /** Builds the JSON schema of a shortcut's arguments. */
    static final class Schema {

        private final ObjectNode root = JSON.createObjectNode().put("type", "object");
        private final ObjectNode properties = root.putObject("properties");
        private final ArrayNode required = root.putArray("required");

        Schema plan() {
            return add(
                    "plan",
                    JSON.createObjectNode().put("type", "string"),
                    "Plan path, e.g. root or acme.web. " + "Defaults to the configured default plan.",
                    false);
        }

        Schema id() {
            return string("id", "Canonical task id, e.g. 2026-12-18:40.", true);
        }

        Schema labels() {
            return add(
                    "labels",
                    JSON.createObjectNode().put("type", "object"),
                    "Label selectors k=v, ANDed with ready=true.",
                    false);
        }

        Schema string(String name, String description, boolean required) {
            return add(name, JSON.createObjectNode().put("type", "string"), description, required);
        }

        Schema integer(String name, String description, boolean required) {
            return add(name, JSON.createObjectNode().put("type", "integer"), description, required);
        }

        Schema bool(String name, String description, boolean required) {
            return add(name, JSON.createObjectNode().put("type", "boolean"), description, required);
        }

        Schema strings(String name, String description, boolean required) {
            ObjectNode property = JSON.createObjectNode().put("type", "array");
            property.putObject("items").put("type", "string");
            return add(name, property, description, required);
        }

        Schema object(String name, String description, boolean required) {
            return add(name, JSON.createObjectNode().put("type", "object"), description, required);
        }

        ObjectNode build() {
            if (required.isEmpty()) {
                root.remove("required");
            }
            return root;
        }

        private Schema add(String name, ObjectNode property, String description, boolean isRequired) {
            property.put("description", description);
            properties.set(name, property);
            if (isRequired) {
                required.add(name);
            }
            return this;
        }
    }
}
