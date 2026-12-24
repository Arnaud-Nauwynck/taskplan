package org.taskplan.cli.cmd;

import static org.taskplan.cli.cmd.ResourceVerbs.canonicalId;
import static org.taskplan.cli.cmd.ResourceVerbs.invalidInput;
import static org.taskplan.cli.cmd.ResourceVerbs.readInput;
import static org.taskplan.cli.cmd.ResourceVerbs.resourcePath;

import java.io.IOException;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.Callable;
import org.taskplan.cli.TaskplanCommand;
import org.taskplan.cli.client.ApiClient;
import org.taskplan.cli.client.ApiResult;
import org.taskplan.cli.cmd.ResourceVerbs.Context;
import org.taskplan.cli.cmd.ResourceVerbs.PlanResult;
import org.taskplan.cli.ids.ShortIds;
import org.taskplan.cli.vcs.GitFiles;
import org.taskplan.client.Json;
import picocli.CommandLine.Command;
import picocli.CommandLine.Model.CommandSpec;
import picocli.CommandLine.Option;
import picocli.CommandLine.Parameters;
import picocli.CommandLine.ParentCommand;
import picocli.CommandLine.Spec;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * {@code taskplan close <id> --reason done|wontdo|duplicate --summary <md|-> (--files <path>... | --files-from-git)
 * [--duplicate-of <id>] [--canceled] [--comment TEXT]} (PRD.md, Agent CLI).
 *
 * <p>The calls it makes, in order:
 *
 * <ol>
 *   <li>one {@code PATCH} of the task (merge-patch): {@code status} ({@code completed}, or {@code canceled} for {@code wontdo},
 *       {@code duplicate} or {@code --canceled}), {@code closeReason}, {@code outputSummary}, {@code outputFiles} and, for a
 *       duplicate, {@code duplicateOf}. The server enforces the close rules ({@code close-reason}, {@code
 *       task-output-required}) and the holder check (409 when another agent holds the claim);
 *   <li>when {@code --comment} is given: one {@code POST} to the {@code comment} type, kind {@code comment};
 *   <li>one {@code DELETE} of the {@code lease} with the task id, which releases the caller's claim. A 404 means there was no
 *       claim and is not an error;
 *   <li>one {@code GET} of all the plan's tasks, and, only when some task is blocked by this one, one {@code GET} of the tasks
 *       with {@code fieldSelector=blockedBy=<id>}, to compute {@code newlyUnblocked}.
 * </ol>
 *
 * <p>For a task inherited from an ancestor plan the patch answers 409 {@code inherited_object}; it is sent again to
 * {@code owningPlan}, and the comment and the lease are addressed there too. {@code newlyUnblocked} is computed from the
 * addressed plan, which sees its own tasks and the inherited ones.
 *
 * <p>Stdout carries {@code {"task": <closed task>, "newlyUnblocked": [<ids>]}}. A task is newly unblocked when it is not
 * closed itself and every one of its other blockers is {@code completed}. A failing step ends the command with its exit code
 * (the task may already be closed when a later step fails).
 */
@Command(name = "close", description = "Close a task with its outputs; reports the tasks this close unblocked.")
public final class CloseCommand implements Callable<Integer> {

    /** The resource type of every close: the task. */
    static final String TYPE = "task";

    /** The comment type, which carries the optional closing comment. */
    static final String COMMENT_TYPE = "comment";

    /** The lease type: a claim on a task, named by the task id. */
    static final String LEASE_TYPE = "lease";

    static final Set<String> REASONS = Set.of("done", "wontdo", "duplicate");

    /** Statuses after which a task is closed. */
    static final Set<String> CLOSED = Set.of("completed", "canceled");

    private static final String MERGE_PATCH = "application/merge-patch+json";

    @ParentCommand
    TaskplanCommand root;

    @Spec
    CommandSpec spec;

    @Parameters(index = "0", paramLabel = "<id>", description = "Task id (short forms accepted).")
    String id;

    @Option(names = "--reason", paramLabel = "done|wontdo|duplicate", description = "Why the task is closed.")
    String reason;

    @Option(names = "--summary", paramLabel = "<markdown|->", description = "Output summary; - reads stdin.")
    String summary;

    @Option(
            names = "--files",
            paramLabel = "<path>",
            arity = "1..*",
            description = "Repo-relative paths of the output files; repeatable.")
    List<String> files = new ArrayList<>();

    @Option(
            names = "--files-from-git",
            description =
                    "Compute the output files from the git workspace (against $TASKPLAN_BASE_REF or the default branch).")
    boolean filesFromGit;

    @Option(
            names = "--duplicate-of",
            paramLabel = "<id>",
            description = "The task this one duplicates (with --reason duplicate).")
    String duplicateOf;

    @Option(names = "--canceled", description = "Set status canceled even for --reason done.")
    boolean canceled;

    @Option(names = "--comment", paramLabel = "<text>", description = "Add a comment after closing.")
    String comment;

    @Override
    public Integer call() {
        Context ctx = Context.of(root, spec);
        if (reason == null || !REASONS.contains(reason)) {
            return ctx.emit(invalidInput("--reason is required: done, wontdo or duplicate"));
        }
        if (summary == null) {
            return ctx.emit(invalidInput("--summary is required: give Markdown text, or - to read stdin"));
        }
        if (filesFromGit == !files.isEmpty()) {
            return ctx.emit(invalidInput(
                    filesFromGit
                            ? "give --files or --files-from-git, not both"
                            : "give --files <path>... or --files-from-git"));
        }
        if ("duplicate".equals(reason) && duplicateOf == null) {
            return ctx.emit(invalidInput("--reason duplicate needs --duplicate-of <id>"));
        }
        if (duplicateOf != null && !"duplicate".equals(reason)) {
            return ctx.emit(invalidInput("--duplicate-of is only valid with --reason duplicate"));
        }

        String canonical;
        String canonicalDuplicate = null;
        try {
            LocalDate today = LocalDate.now();
            canonical = canonicalId(TYPE, id, today);
            if (duplicateOf != null) {
                canonicalDuplicate = canonicalId(TYPE, duplicateOf, today);
            }
        } catch (IllegalArgumentException e) {
            return ctx.emit(ShortIds.invalidProblem(e));
        }

        String summaryText;
        try {
            summaryText = "-".equals(summary) ? readInput("-") : summary;
        } catch (IOException e) {
            return ctx.emit(invalidInput("cannot read summary: " + e.getMessage()));
        }

        TreeSet<String> outputFiles = new TreeSet<>();
        if (filesFromGit) {
            try {
                outputFiles.addAll(
                        GitFiles.changedFiles(Path.of("").toAbsolutePath(), System.getenv(GitFiles.BASE_REF_ENV)));
            } catch (IOException e) {
                return ctx.emit(invalidInput("cannot list changed files from git: " + e.getMessage()));
            }
        } else {
            outputFiles.addAll(files);
        }

        String patch = Json.write(closePatch(summaryText, outputFiles, canonicalDuplicate), false);
        PlanResult closed = ResourceVerbs.onOwningPlan(
                ctx.plan(),
                plan -> ctx.client().send("PATCH", resourcePath(plan, TYPE, canonical), patch, MERGE_PATCH));
        ApiResult patched = closed.result();
        if (!isSuccess(patched)) {
            return ctx.emit(patched);
        }

        if (comment != null) {
            ObjectNode body = Json.mapper().createObjectNode();
            body.put("task", canonical);
            body.put("kind", "comment");
            body.put("body", comment);
            ApiResult created =
                    ctx.client().send("POST", resourcePath(closed.plan(), COMMENT_TYPE, null), Json.write(body, false));
            if (!isSuccess(created)) {
                return ctx.emit(created);
            }
        }

        ApiResult lease = ctx.client().send("DELETE", resourcePath(closed.plan(), LEASE_TYPE, canonical), null);
        if (!isSuccess(lease) && lease.status() != 404) {
            return ctx.emit(lease);
        }

        ApiResult unblocked = newlyUnblocked(ctx.client(), ctx.plan(), canonical);
        if (!isSuccess(unblocked)) {
            return ctx.emit(unblocked);
        }
        ObjectNode out = Json.mapper().createObjectNode();
        out.set("task", Json.mapper().readTree(patched.body()));
        ArrayNode ids = out.putArray("newlyUnblocked");
        Json.mapper().readTree(unblocked.body()).path("items").forEach(node -> ids.add(node.asString()));
        return ctx.emit(new ApiResult(patched.status(), Json.write(out, false)));
    }

    /** The merge-patch that closes the task. {@code canceled} is used for wontdo, duplicate and {@code --canceled}. */
    ObjectNode closePatch(String summaryText, Set<String> outputFiles, String canonicalDuplicate) {
        ObjectNode patch = Json.mapper().createObjectNode();
        boolean cancel = canceled || !"done".equals(reason);
        patch.put("status", cancel ? "canceled" : "completed");
        patch.put("closeReason", reason);
        patch.put("outputSummary", summaryText);
        ArrayNode files = patch.putArray("outputFiles");
        outputFiles.forEach(files::add);
        if (canonicalDuplicate != null) {
            patch.put("duplicateOf", canonicalDuplicate);
        }
        return patch;
    }

    /**
     * The ids of the tasks that closing {@code closedId} unblocked: a list of the tasks blocked by it (one call), and, when
     * there are any, a list of all the plan's tasks for their other blockers' statuses (one more call). Returns a success
     * result with {@code {"items":[ids]}} or the failing result.
     */
    static ApiResult newlyUnblocked(ApiClient client, String plan, String closedId) {
        String taskPath = resourcePath(plan, TYPE, null);
        ApiResult dependants =
                ResourceVerbs.listAll(client, taskPath, Map.of("fieldSelector", "blockedBy=" + closedId));
        if (!isSuccess(dependants)) {
            return dependants;
        }
        ObjectNode result = Json.mapper().createObjectNode();
        ArrayNode ids = result.putArray("items");
        try {
            JsonNode dependantItems = Json.mapper().readTree(dependants.body()).path("items");
            if (dependantItems.isEmpty()) {
                return new ApiResult(200, Json.write(result, false));
            }
            ApiResult all = ResourceVerbs.listAll(client, taskPath, Map.of());
            if (!isSuccess(all)) {
                return all;
            }
            JsonNode allItems = Json.mapper().readTree(all.body()).path("items");
            unblockedBy(closedId, dependantItems, allItems).forEach(ids::add);
        } catch (RuntimeException e) {
            return ApiResult.localProblem(
                    ApiResult.NO_RESPONSE, 500, "invalid-response", "Invalid response", e.getMessage());
        }
        return new ApiResult(200, Json.write(result, false));
    }

    /**
     * The sorted ids of {@code dependants} that {@code closedId} unblocked, given all the plan's {@code allTasks}. A dependant
     * already closed is skipped; any other blocker besides {@code closedId} must have status {@code completed}.
     */
    static List<String> unblockedBy(String closedId, JsonNode dependants, JsonNode allTasks) {
        Map<String, String> statusById = new HashMap<>();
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

    private static boolean isSuccess(ApiResult result) {
        return result.status() >= 200 && result.status() < 300;
    }
}
