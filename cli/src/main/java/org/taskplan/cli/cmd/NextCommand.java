package org.taskplan.cli.cmd;

import static org.taskplan.cli.cmd.ResourceVerbs.invalidInput;
import static org.taskplan.cli.cmd.ResourceVerbs.query;
import static org.taskplan.cli.cmd.ResourceVerbs.resourcePath;

import java.io.PrintWriter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ThreadLocalRandom;
import org.taskplan.cli.TaskplanCommand;
import org.taskplan.cli.client.ApiClient;
import org.taskplan.cli.client.ApiResult;
import org.taskplan.cli.client.ExitCodes;
import org.taskplan.cli.cmd.ResourceVerbs.Context;
import org.taskplan.client.Json;
import picocli.CommandLine.Command;
import picocli.CommandLine.Model.CommandSpec;
import picocli.CommandLine.Option;
import picocli.CommandLine.ParentCommand;
import picocli.CommandLine.Spec;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * {@code taskplan next [--limit N] [-l k=v]... [--type kind] [--claim]} (PRD.md, {@code next} definition).
 *
 * <p>Without {@code --claim} it lists the ready tasks: {@code GET /plans/{plan}/task} with
 * {@code labelSelector=ready=true[,k=v]}, {@code fieldSelector=kind=<kind>} when {@code --type} is given, and
 * {@code sort=priority,createdTime} (priority ascending, then age). Runner tasks (a non-empty {@code workspaceSelector}) are
 * left out, as they belong to a pool, not to a self-driven agent.
 *
 * <p>With {@code --claim} it is a client loop (decision taken in taskplan-hde.13): list the first K candidates (K is
 * {@code --limit}, default 5), shuffle them to reduce collisions between agents, and try to create the lease of each in
 * turn; a 409 or 404 moves on to the next candidate, and a successful lease is followed by {@code status: started} as for
 * {@code claim}. When every candidate of a round fails the list is read once more and the new candidates are tried. Stdout
 * is the claimed task; when nothing could be claimed it is {@code {"claimed":null}} and the exit code is 2.
 */
@Command(
        name = "next",
        description = "List ready tasks (priority, then age); --claim leases the first one that can be claimed.")
public final class NextCommand implements Callable<Integer> {

    /** Candidates tried per round of {@code --claim} when {@code --limit} is not given. */
    static final int DEFAULT_CANDIDATES = 5;

    /** Lists read by {@code --claim}: the first, and one re-list after every candidate of the first round lost. */
    static final int MAX_ROUNDS = 2;

    /** Label selector that makes a task ready (computed by the ready operator). */
    static final String READY_SELECTOR = "ready=true";

    /** Server sort keys: priority ascending, then creation time ascending. */
    static final String SORT = "priority,createdTime";

    @ParentCommand
    TaskplanCommand root;

    @Spec
    CommandSpec spec;

    @Option(
            names = "--limit",
            paramLabel = "<N>",
            description = "List page size; with --claim, the number of candidates tried per round (default 5).")
    Integer limit;

    @Option(
            names = {"-l", "--label"},
            paramLabel = "<k=v>",
            description = "Extra label selector, ANDed with ready=true; repeatable.")
    List<String> labels = new ArrayList<>();

    @Option(
            names = "--type",
            paramLabel = "<kind>",
            description = "Only tasks of this kind (fieldSelector kind=<kind>).")
    String kind;

    @Option(
            names = "--claim",
            description = "Lease one of the ready tasks (shuffled first candidates) and mark it started.")
    boolean claim;

    @Override
    public Integer call() {
        Context ctx = Context.of(root, spec);
        if (limit != null && limit < 1) {
            return ctx.emit(invalidInput("--limit must be at least 1"));
        }
        String labelSelector;
        try {
            labelSelector = labelSelector(labels);
        } catch (IllegalArgumentException e) {
            return ctx.emit(invalidInput(e.getMessage()));
        }
        String fieldSelector = kind == null || kind.isBlank() ? null : "kind=" + kind.strip();
        if (claim) {
            return claim(ctx, labelSelector, fieldSelector, limit == null ? DEFAULT_CANDIDATES : limit);
        }
        ApiResult listed = list(ctx.client(), ctx.plan(), labelSelector, fieldSelector, limit);
        if (isSuccess(listed)) {
            listed = new ApiResult(listed.status(), withoutRunnerTasks(listed.body()));
        }
        return ctx.emit(listed);
    }

    /** The client loop of {@code --claim}: list, shuffle, lease one candidate at a time. */
    private int claim(Context ctx, String labelSelector, String fieldSelector, int candidates) {
        ApiClient client = ctx.client();
        String agent = root.config().agent();
        Set<String> attempted = new HashSet<>();
        for (int round = 0; round < MAX_ROUNDS; round++) {
            ApiResult listed = list(client, ctx.plan(), labelSelector, fieldSelector, candidates);
            if (!isSuccess(listed)) {
                return ctx.emit(listed);
            }
            List<JsonNode> fresh = new ArrayList<>();
            for (JsonNode task : candidatesOf(listed.body())) {
                if (!attempted.contains(task.path("id").stringValue())) {
                    fresh.add(task);
                }
            }
            if (fresh.isEmpty()) {
                break;
            }
            List<JsonNode> tried = shuffled(fresh, ThreadLocalRandom.current());
            if (tried.size() > candidates) {
                tried = tried.subList(0, candidates);
            }
            for (JsonNode task : tried) {
                String taskId = task.path("id").stringValue();
                attempted.add(taskId);
                ApiResult result = tryClaim(client, ctx.plan(), taskId, agent);
                if (isSuccess(result)) {
                    return ctx.emit(result);
                }
                if (!lostRace(result)) {
                    return ctx.emit(result);
                }
            }
        }
        return nothingClaimed(ctx.spec());
    }

    /**
     * Creates the lease of one candidate, then marks it started; releases the lease again if the status change fails. The
     * result is the patched task on success, else the failing response (a 409 or 404 means another agent won).
     */
    private static ApiResult tryClaim(ApiClient client, String plan, String taskId, String agent) {
        ObjectNode body = Json.mapper().createObjectNode();
        body.put("id", taskId);
        body.put("resourceType", ClaimCommand.TASK_TYPE);
        if (agent != null) {
            body.put("agent", agent);
        }
        ApiResult lease =
                client.send("POST", resourcePath(plan, ClaimCommand.LEASE_TYPE, null), Json.write(body, false));
        if (!isSuccess(lease)) {
            return lease;
        }
        ApiResult started = ClaimCommand.patchStatus(client, plan, taskId, "started");
        if (!isSuccess(started)) {
            client.send("DELETE", resourcePath(plan, ClaimCommand.LEASE_TYPE, taskId), null);
        }
        return started;
    }

    /** Prints {@code {"claimed":null}} and returns exit code 2 (nothing ready could be claimed). */
    private static int nothingClaimed(CommandSpec spec) {
        ObjectNode none = Json.mapper().createObjectNode();
        none.putNull("claimed");
        PrintWriter out = spec.commandLine().getOut();
        out.println(Json.write(none, false));
        out.flush();
        return ExitCodes.NOTHING_READY;
    }

    /** GET of the ready tasks, ordered, with the optional kind filter and page size. */
    private static ApiResult list(
            ApiClient client, String plan, String labelSelector, String fieldSelector, Integer pageLimit) {
        Map<String, String> params = new LinkedHashMap<>();
        params.put("labelSelector", labelSelector);
        params.put("fieldSelector", fieldSelector);
        params.put("sort", SORT);
        params.put("limit", pageLimit == null ? null : pageLimit.toString());
        return client.send("GET", resourcePath(plan, ClaimCommand.TASK_TYPE, null) + query(params), null);
    }

    /** {@code ready=true} followed by each {@code k=v} of {@code --label}; a label must have a key and an {@code =}. */
    static String labelSelector(List<String> labels) {
        List<String> parts = new ArrayList<>();
        parts.add(READY_SELECTOR);
        for (String label : labels) {
            int eq = label.indexOf('=');
            if (eq <= 0) {
                throw new IllegalArgumentException("--label must be k=v: " + label);
            }
            parts.add(label.strip());
        }
        return String.join(",", parts);
    }

    /** The items of a list body that are self-driven candidates: an id, and no workspace selector. */
    static List<JsonNode> candidatesOf(String listBody) {
        List<JsonNode> kept = new ArrayList<>();
        if (listBody == null || listBody.isBlank()) {
            return kept;
        }
        for (JsonNode item : Json.mapper().readTree(listBody).path("items")) {
            if (item.path("id").isString() && !isRunnerTask(item)) {
                kept.add(item);
            }
        }
        return kept;
    }

    /** The list body with its runner tasks removed (the body is returned as is when it has no items array). */
    static String withoutRunnerTasks(String listBody) {
        if (listBody == null || listBody.isBlank()) {
            return listBody == null ? "" : listBody;
        }
        JsonNode node = Json.mapper().readTree(listBody);
        if (!(node instanceof ObjectNode object) || !object.path("items").isArray()) {
            return listBody;
        }
        ArrayNode kept = Json.mapper().createArrayNode();
        for (JsonNode item : object.path("items")) {
            if (!isRunnerTask(item)) {
                kept.add(item);
            }
        }
        object.set("items", kept);
        return Json.write(object, false);
    }

    /** A runner task has a workspace selector with at least one entry; null and {@code {}} do not count. */
    static boolean isRunnerTask(JsonNode task) {
        JsonNode selector = task.get("workspaceSelector");
        return selector != null && !selector.isNull() && !(selector.isObject() && selector.isEmpty());
    }

    /** A copy of {@code items} in random order (the input is not changed). */
    static List<JsonNode> shuffled(List<JsonNode> items, Random random) {
        List<JsonNode> copy = new ArrayList<>(items);
        Collections.shuffle(copy, random);
        return copy;
    }

    /** A 409 (lease held, or task no longer ready) or 404 (task gone) means another agent got there first. */
    private static boolean lostRace(ApiResult result) {
        return result.status() == 409 || result.status() == 404;
    }

    private static boolean isSuccess(ApiResult result) {
        return result.status() >= 200 && result.status() < 300;
    }
}
