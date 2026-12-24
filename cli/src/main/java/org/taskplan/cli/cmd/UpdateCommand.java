package org.taskplan.cli.cmd;

import static org.taskplan.cli.cmd.ResourceVerbs.canonicalId;
import static org.taskplan.cli.cmd.ResourceVerbs.invalidInput;
import static org.taskplan.cli.cmd.ResourceVerbs.readInput;
import static org.taskplan.cli.cmd.ResourceVerbs.resourcePath;

import java.io.IOException;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import org.taskplan.cli.TaskplanCommand;
import org.taskplan.cli.client.ApiResult;
import org.taskplan.cli.cmd.ResourceVerbs.Context;
import org.taskplan.cli.cmd.ResourceVerbs.PlanResult;
import org.taskplan.cli.ids.ShortIds;
import org.taskplan.client.Json;
import picocli.CommandLine.Command;
import picocli.CommandLine.Model.CommandSpec;
import picocli.CommandLine.Option;
import picocli.CommandLine.Parameters;
import picocli.CommandLine.ParentCommand;
import picocli.CommandLine.Spec;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * {@code taskplan update <id> [--set field=value...] [--label k=v...] [--blocked-by <id>...] [--remove-blocked-by <id>...]
 * [--comment TEXT|-] [--context <file|->] [--if-match V]} (PRD.md, Agent CLI).
 *
 * <p>The task-specific shortcut over the generic verbs. The calls it makes, in order:
 *
 * <ol>
 *   <li>when {@code --blocked-by} or {@code --remove-blocked-by} is given: {@code GET} the task, to know its current
 *       {@code blockedBy} list and its {@code version};
 *   <li>when there are field changes: one {@code PATCH} with a merge-patch body. {@code --if-match} is sent as given;
 *       otherwise, when the task was read in step 1, its version is sent, so a concurrent change is not overwritten. A
 *       {@code version_conflict} then repeats steps 1 and 2, a bounded number of times;
 *   <li>when there is {@code --comment} or {@code --context}: one {@code POST} to the {@code comment} type, with kind
 *       {@code comment} or {@code context}. It runs after the patch, and only if the patch succeeded.
 * </ol>
 *
 * <p>So a call applies at most one patch and one comment, with one extra {@code GET} per patch attempt for the blocked-by
 * lists. Stdout carries the updated task when fields changed (the comment is then created silently), or the new comment when only a
 * comment was added. A failing call ends the command with its exit code; a 409 (for example from the holder check) is exit
 * code 3.
 *
 * <p>{@code --set} values are parsed as JSON when they are valid JSON (so {@code priority=2} is a number, {@code
 * done=true} a boolean), otherwise taken as a string. Dotted fields address nested objects: {@code --set labels.ready=true}.
 */
@Command(
        name = "update",
        description = "Update a task: merge-patch fields, edit blockedBy, and/or add a comment or context.")
public final class UpdateCommand implements Callable<Integer> {

    /** The resource type of every update: the task. */
    static final String TYPE = "task";

    /** The comment type, which carries comments and appended context. */
    static final String COMMENT_TYPE = "comment";

    private static final String MERGE_PATCH = "application/merge-patch+json";

    /** Attempts of a {@code blockedBy} edit without {@code --if-match} while other writers change the task. */
    static final int MAX_UPDATE_ATTEMPTS = 10;

    @ParentCommand
    TaskplanCommand root;

    @Spec
    CommandSpec spec;

    @Parameters(index = "0", paramLabel = "<id>", description = "Task id (short forms accepted).")
    String id;

    @Option(
            names = "--set",
            paramLabel = "field=value",
            description = "Set a field (dotted for nested, e.g. labels.ready=true); repeatable.")
    List<String> sets = new ArrayList<>();

    @Option(names = "--label", paramLabel = "k=v", description = "Set a label; repeatable.")
    List<String> labels = new ArrayList<>();

    @Option(names = "--blocked-by", paramLabel = "<id>", description = "Add a task this one is blocked by; repeatable.")
    List<String> blockedBy = new ArrayList<>();

    @Option(
            names = "--remove-blocked-by",
            paramLabel = "<id>",
            description = "Remove a task from blockedBy; repeatable.")
    List<String> removeBlockedBy = new ArrayList<>();

    @Option(names = "--comment", paramLabel = "<text|->", description = "Add a comment; - reads stdin.")
    String comment;

    @Option(names = "--context", paramLabel = "<file|->", description = "Append context from a file, or - for stdin.")
    String context;

    @Option(
            names = "--if-match",
            paramLabel = "<version>",
            description = "Apply the field changes only if the version still matches.")
    String ifMatch;

    @Override
    public Integer call() {
        Context ctx = Context.of(root, spec);
        if (sets.isEmpty()
                && labels.isEmpty()
                && blockedBy.isEmpty()
                && removeBlockedBy.isEmpty()
                && comment == null
                && context == null) {
            return ctx.emit(
                    invalidInput(
                            "nothing to update: give --set, --label, --blocked-by, --remove-blocked-by, --comment or --context"));
        }
        if (comment != null && context != null) {
            return ctx.emit(invalidInput("give --comment or --context, not both"));
        }

        String canonical;
        List<String> addIds;
        List<String> removeIds;
        try {
            LocalDate today = LocalDate.now();
            canonical = canonicalId(TYPE, id, today);
            addIds = canonicalIds(blockedBy, today);
            removeIds = canonicalIds(removeBlockedBy, today);
        } catch (IllegalArgumentException e) {
            return ctx.emit(ShortIds.invalidProblem(e));
        }

        String commentKind = comment != null ? "comment" : context != null ? "context" : null;
        String commentText;
        try {
            commentText = commentText();
        } catch (IOException e) {
            return ctx.emit(invalidInput("cannot read " + context + ": " + e.getMessage()));
        }

        String plan = ctx.plan();
        ObjectNode patch;
        try {
            patch = buildPatch();
        } catch (IllegalArgumentException e) {
            return ctx.emit(invalidInput(e.getMessage()));
        }

        ApiResult result = null;
        if (!patch.isEmpty() || !addIds.isEmpty() || !removeIds.isEmpty()) {
            PlanResult patched = patchTask(ctx, canonical, patch, addIds, removeIds);
            plan = patched.plan();
            result = patched.result();
            if (!isSuccess(result)) {
                return ctx.emit(result);
            }
        }

        if (commentKind != null) {
            ObjectNode body = Json.mapper().createObjectNode();
            body.put("task", canonical);
            body.put("kind", commentKind);
            body.put("body", commentText);
            ApiResult created =
                    ctx.client().send("POST", resourcePath(plan, COMMENT_TYPE, null), Json.write(body, false));
            if (!isSuccess(created)) {
                return ctx.emit(created);
            }
            if (result == null) {
                result = created;
            }
        }
        return ctx.emit(result);
    }

    /**
     * The PATCH of the field changes. A {@code blockedBy} edit reads the task first and, without {@code --if-match}, sends
     * the version it read, so a concurrent change of the list is not overwritten. Other writers (such as the ready
     * operator's labels) may bump that version before the PATCH arrives: the caller asked for no precondition, so the task
     * is read and the list computed again, at most {@link #MAX_UPDATE_ATTEMPTS} times.
     *
     * <p>An inherited task is patched in the plan that owns it (see {@link ResourceVerbs#onOwningPlan}).
     *
     * @return the response of the PATCH, or of the GET when that fails, with the plan it addressed
     */
    private PlanResult patchTask(Context ctx, String taskId, ObjectNode patch, List<String> add, List<String> remove) {
        String path = resourcePath(ctx.plan(), TYPE, taskId);
        boolean editsBlockedBy = !add.isEmpty() || !remove.isEmpty();
        for (int attempt = 1; ; attempt++) {
            String version = ifMatch;
            if (editsBlockedBy) {
                ApiResult current = ctx.client().send("GET", path, null);
                if (!isSuccess(current)) {
                    return new PlanResult(ctx.plan(), current);
                }
                JsonNode task = Json.mapper().readTree(current.body());
                Set<String> ids = new LinkedHashSet<>();
                task.path("blockedBy").forEach(node -> ids.add(node.asString()));
                ids.addAll(add);
                ids.removeAll(remove);
                var array = patch.putArray("blockedBy");
                ids.forEach(array::add);
                if (version == null && task.path("version").isIntegralNumber()) {
                    version = task.path("version").asString();
                }
            }
            Map<String, String> headers = version == null ? Map.of() : Map.of("If-Match", "\"" + version + "\"");
            String body = Json.write(patch, false);
            PlanResult patched = ResourceVerbs.onOwningPlan(
                    ctx.plan(),
                    plan -> ctx.client().send("PATCH", resourcePath(plan, TYPE, taskId), body, MERGE_PATCH, headers));
            boolean outdatedRead = editsBlockedBy && ifMatch == null && isVersionConflict(patched.result());
            if (!outdatedRead || attempt >= MAX_UPDATE_ATTEMPTS) {
                return patched;
            }
        }
    }

    /** The text of {@code --comment} (where {@code -} reads stdin) or of {@code --context} (a file or stdin); null if none. */
    private String commentText() throws IOException {
        if (comment != null) {
            return "-".equals(comment) ? readInput("-") : comment;
        }
        if (context != null) {
            return readInput(context);
        }
        return null;
    }

    /**
     * The merge-patch of the field changes: {@code --set} fields (dotted paths nest), {@code --label} entries under
     * {@code labels}. The blockedBy list is added later, once the task is read. Empty when there are no field changes.
     *
     * @throws IllegalArgumentException for a malformed {@code --set} or {@code --label}, or a conflicting field
     */
    ObjectNode buildPatch() {
        ObjectNode patch = Json.mapper().createObjectNode();
        for (String assignment : sets) {
            applySet(patch, assignment);
        }
        if (!labels.isEmpty()) {
            ObjectNode labelObject = objectAt(patch, "labels");
            TaskDraft.parseLabels(labels).forEach(labelObject::put);
        }
        if (patch.has("blockedBy") && (!blockedBy.isEmpty() || !removeBlockedBy.isEmpty())) {
            throw new IllegalArgumentException("--set blockedBy conflicts with --blocked-by / --remove-blocked-by");
        }
        return patch;
    }

    /** Applies {@code path=value} to {@code patch}: the value is JSON when it parses as one, else a string. */
    static void applySet(ObjectNode patch, String assignment) {
        int eq = assignment.indexOf('=');
        if (eq <= 0) {
            throw new IllegalArgumentException("--set must be field=value: '" + assignment + "'");
        }
        String[] segments = assignment.substring(0, eq).split("\\.", -1);
        for (String segment : segments) {
            if (segment.isEmpty()) {
                throw new IllegalArgumentException("--set field has an empty segment: '" + assignment + "'");
            }
        }
        String raw = assignment.substring(eq + 1);
        ObjectNode parent = patch;
        for (int i = 0; i < segments.length - 1; i++) {
            parent = objectAt(parent, segments[i]);
        }
        parent.set(segments[segments.length - 1], valueOf(raw));
    }

    /** The value as JSON when the whole text is one JSON value, else as a string. */
    static JsonNode valueOf(String raw) {
        try {
            JsonNode node = Json.mapper()
                    .readerFor(JsonNode.class)
                    .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                    .readTree(raw);
            if (node != null && !node.isMissingNode()) {
                return node;
            }
        } catch (RuntimeException e) {
            // Not JSON: the value is the text itself.
        }
        return Json.mapper().getNodeFactory().stringNode(raw);
    }

    /** The object at {@code parent.name}, created when absent; a non-object there is a conflict. */
    private static ObjectNode objectAt(ObjectNode parent, String name) {
        JsonNode existing = parent.get(name);
        if (existing == null) {
            return parent.putObject(name);
        }
        if (existing instanceof ObjectNode object) {
            return object;
        }
        throw new IllegalArgumentException("--set " + name + " conflicts with a non-object value");
    }

    private static List<String> canonicalIds(List<String> ids, LocalDate today) {
        List<String> out = new ArrayList<>();
        for (String id : ids) {
            out.add(canonicalId(TYPE, id, today));
        }
        return out;
    }

    private static boolean isVersionConflict(ApiResult result) {
        return result.status() == 409
                && "version_conflict"
                        .equals(Json.mapper()
                                .readTree(result.body())
                                .path("code")
                                .asString(""));
    }

    private static boolean isSuccess(ApiResult result) {
        return result.status() >= 200 && result.status() < 300;
    }
}
