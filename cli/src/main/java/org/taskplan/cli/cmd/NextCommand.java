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
import java.util.function.IntUnaryOperator;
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
 * left out, as they belong to a pool, not to a self-driven agent. Since they are filtered here, further pages are read
 * (following {@code continue}) until the page size is filled with other tasks or the list ends; each further page asks for
 * the missing number only, so the returned {@code continue} token skips nothing.
 *
 * <p>With {@code --claim} it is a client loop (decision taken in taskplan-hde.13): list the first K candidates (K is
 * {@code --limit}, default 5; runner tasks and tasks already tried do not count), shuffle them to reduce collisions between agents, and try to create the lease of each in
 * turn; a 409 or 404 moves on to the next candidate, and a successful lease is followed by {@code status: started} as for
 * {@code claim}, both in the plan of the listed task (an ancestor's for an inherited one). When every candidate of a round fails the list is read once more and the new candidates are tried. Stdout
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

    /** Page size of the server when a list names none: what {@code next} without {@code --limit} fills. */
    static final int DEFAULT_PAGE_SIZE = 100;

    /** Largest page the server serves; {@code --claim} reads past runner tasks with it, as it needs no continue token. */
    static final int MAX_PAGE_SIZE = 500;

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
        String fieldSelector = kind == null || kind.isBlank() ? null : "kind=" + quoted(kind.strip());
        if (claim) {
            return claim(ctx, labelSelector, fieldSelector, limit == null ? DEFAULT_CANDIDATES : limit);
        }
        int wanted = limit == null ? DEFAULT_PAGE_SIZE : limit;
        return ctx.emit(list(ctx.client(), ctx.plan(), labelSelector, fieldSelector, limit, wanted, n -> n, Set.of()));
    }

    /** A field selector value: double-quoted unless it is a bare token (PRD.md, field selector grammar). */
    private static String quoted(String value) {
        return value.matches("[\\p{L}\\p{N}._:\\-@/]+")
                ? value
                : "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
    }

    /** The client loop of {@code --claim}: list, shuffle, lease one candidate at a time. */
    private int claim(Context ctx, String labelSelector, String fieldSelector, int candidates) {
        ApiClient client = ctx.client();
        String agent = root.config().agent();
        Set<String> attempted = new HashSet<>();
        for (int round = 0; round < MAX_ROUNDS; round++) {
            ApiResult listed = list(
                    client,
                    ctx.plan(),
                    labelSelector,
                    fieldSelector,
                    candidates,
                    candidates,
                    missing -> MAX_PAGE_SIZE,
                    attempted);
            if (!isSuccess(listed)) {
                return ctx.emit(listed);
            }
            List<JsonNode> fresh = new ArrayList<>();
            for (JsonNode task : itemsOf(listed.body())) {
                if (task.path("id").isString()) {
                    fresh.add(task);
                }
            }
            if (fresh.isEmpty()) {
                break;
            }
            List<JsonNode> first = fresh.subList(0, Math.min(candidates, fresh.size()));
            for (JsonNode task : shuffled(first, ThreadLocalRandom.current())) {
                String taskId = task.path("id").stringValue();
                attempted.add(taskId);
                // an inherited task is leased and patched in the plan that owns it
                String owner = task.path("plan").asString(ctx.plan());
                ApiResult result = tryClaim(client, owner, taskId, agent);
                if (isSuccess(result)) {
                    return ctx.emit(result);
                }
                // a role in a sub-plan may not reach an ancestor's tasks: go on with the other candidates
                boolean forbiddenInherited = result.status() == 403 && !owner.equals(ctx.plan());
                if (!lostRace(result) && !forbiddenInherited) {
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

    /**
     * GET of the ready tasks, ordered, with the optional kind filter, without the runner tasks and the tasks in
     * {@code skip}. Further pages are read until {@code wanted} tasks are kept or the list ends. The first page has
     * {@code pageLimit} items (null: the server default); {@code nextLimit} gives the size of a further page from the number
     * of tasks still missing. The result is the last page with the kept tasks as its items; a failed or unexpected response
     * is returned as is.
     */
    private static ApiResult list(
            ApiClient client,
            String plan,
            String labelSelector,
            String fieldSelector,
            Integer pageLimit,
            int wanted,
            IntUnaryOperator nextLimit,
            Set<String> skip) {
        Map<String, String> params = new LinkedHashMap<>();
        params.put("labelSelector", labelSelector);
        params.put("fieldSelector", fieldSelector);
        params.put("sort", SORT);
        params.put("limit", pageLimit == null ? null : pageLimit.toString());
        ArrayNode kept = Json.mapper().createArrayNode();
        while (true) {
            ApiResult listed =
                    client.send("GET", resourcePath(plan, ClaimCommand.TASK_TYPE, null) + query(params), null);
            if (!isSuccess(listed) || listed.body() == null || listed.body().isBlank()) {
                return listed;
            }
            if (!(Json.mapper().readTree(listed.body()) instanceof ObjectNode page)
                    || !page.path("items").isArray()) {
                return listed;
            }
            for (JsonNode item : page.path("items")) {
                if (!isRunnerTask(item) && !skip.contains(item.path("id").asString(""))) {
                    kept.add(item);
                }
            }
            JsonNode next = page.path("continue");
            if (kept.size() >= wanted || !next.isString()) {
                page.set("items", kept);
                return new ApiResult(listed.status(), Json.write(page, false));
            }
            params.put("continue", next.stringValue());
            params.put("limit", Integer.toString(nextLimit.applyAsInt(wanted - kept.size())));
        }
    }

    /** The items of a list body; none when the body is empty. */
    private static Iterable<JsonNode> itemsOf(String listBody) {
        return listBody == null || listBody.isBlank()
                ? List.of()
                : Json.mapper().readTree(listBody).path("items");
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
