package org.taskplan.cli.cmd;

import java.io.IOException;
import java.io.PrintWriter;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.function.Function;
import org.taskplan.cli.TaskplanCommand;
import org.taskplan.cli.client.ApiClient;
import org.taskplan.cli.client.ApiResult;
import org.taskplan.cli.client.ExitCodes;
import org.taskplan.cli.client.ResultPrinter;
import org.taskplan.cli.ids.ShortIds;
import org.taskplan.client.Json;
import picocli.CommandLine.Command;
import picocli.CommandLine.Model.CommandSpec;
import picocli.CommandLine.Option;
import picocli.CommandLine.ParameterException;
import picocli.CommandLine.Parameters;
import picocli.CommandLine.ParentCommand;
import picocli.CommandLine.Spec;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * The generic, kubectl-style verbs that work on any type (PRD.md, Agent CLI): {@code get}, {@code list}, {@code create},
 * {@code apply}, {@code patch}, {@code delete} and {@code watch}. Every verb is scoped to the plan given by {@code --plan}
 * (or {@code TASKPLAN_PLAN}, or the config file).
 *
 * <p>Stdout carries only the JSON the server returned (or the NDJSON stream for {@code watch}); a local failure is a problem
 * document on stdout with its exit code, as for any API error.
 */
public final class ResourceVerbs {

    /** Types whose ids are day-based and so accept the short id forms of {@link ShortIds}. */
    static final Set<String> DAY_ID_TYPES = Set.of("task");

    /** A response, and the plan that the request which got it addressed. */
    record PlanResult(String plan, ApiResult result) {}

    /**
     * Sends a write through {@code plan}; when the server refuses it because the object is inherited from an ancestor plan
     * (409 {@code inherited_object}), sends it again through the owning plan it names (PRD.md, Plan).
     */
    static PlanResult onOwningPlan(String plan, Function<String, ApiResult> write) {
        ApiResult result = write.apply(plan);
        String owner = owningPlan(result);
        return owner == null ? new PlanResult(plan, result) : new PlanResult(owner, write.apply(owner));
    }

    /** The {@code owningPlan} of a 409 {@code inherited_object} problem; null for any other response. */
    static String owningPlan(ApiResult result) {
        if (result.status() != 409 || result.body() == null || result.body().isBlank()) {
            return null;
        }
        JsonNode problem = Json.mapper().readTree(result.body());
        return "inherited_object".equals(problem.path("code").asString(""))
                ? problem.path("owningPlan").asString(null)
                : null;
    }

    /** Pause before a watch reconnects after a dropped connection. */
    static final long RECONNECT_DELAY_MILLIS = 1_000;

    private static final String MERGE_PATCH = "application/merge-patch+json";

    private ResourceVerbs() {}

    /** {@code /plans/{plan}/{type}[/{id}]}, each segment URL-encoded. */
    static String resourcePath(String plan, String type, String id) {
        String path = "/plans/" + encode(plan) + "/" + encode(type);
        return id == null ? path : path + "/" + encode(id);
    }

    /** Appends the non-null parameters as a query string (empty when there are none). */
    static String query(Map<String, String> params) {
        StringBuilder query = new StringBuilder();
        params.forEach((name, value) -> {
            if (value != null) {
                query.append(query.isEmpty() ? '?' : '&')
                        .append(encode(name))
                        .append('=')
                        .append(encode(value));
            }
        });
        return query.toString();
    }

    /** The text of a string field of a resource body, or null when it is missing or blank. */
    static String textOf(JsonNode body, String field) {
        JsonNode value = body.get(field);
        if (value == null || !value.isString() || value.stringValue().isBlank()) {
            return null;
        }
        return value.stringValue();
    }

    static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20");
    }

    /** The canonical id for {@code type}: short forms are expanded for day-based types, other ids are kept as given. */
    static String canonicalId(String type, String id, LocalDate today) {
        return DAY_ID_TYPES.contains(type) ? ShortIds.expand(id, today) : id;
    }

    /** Reads a request body from {@code source}: {@code -} is stdin, anything else a file. */
    static String readInput(String source) throws IOException {
        if ("-".equals(source)) {
            return new String(System.in.readAllBytes(), StandardCharsets.UTF_8);
        }
        return Files.readString(Path.of(source), StandardCharsets.UTF_8);
    }

    /** A problem document for a request the client could not build (no call reached the server). */
    static ApiResult invalidInput(String detail) {
        return ApiResult.localProblem(400, 400, "invalid-input", "Invalid input", detail);
    }

    /** The client and plan of one invocation. A missing plan is a usage error (exit code 2). */
    record Context(ApiClient client, String plan, boolean pretty, CommandSpec spec) {

        static Context of(TaskplanCommand root, CommandSpec spec) {
            var config = root.config();
            if (config.plan() == null) {
                throw new ParameterException(
                        spec.commandLine(), "No plan: pass --plan <path> or set TASKPLAN_PLAN (or config key plan)");
            }
            return new Context(
                    ApiClient.create(config, System.getenv()),
                    config.plan(),
                    root.options().pretty(),
                    spec);
        }

        /** Writes the result body to stdout, adds a newline and returns the exit code for the result. */
        int emit(ApiResult result) {
            return emit(result, false);
        }

        int emit(ApiResult result, boolean ignoreEmptyBody) {
            PrintWriter out = spec.commandLine().getOut();
            try {
                int code = ResultPrinter.print(result, pretty, false, out);
                if (!(ignoreEmptyBody && result.body().isEmpty())) {
                    out.println();
                }
                out.flush();
                return code;
            } catch (IOException e) {
                throw new IllegalStateException(e);
            }
        }
    }

    /**
     * Lists every page of {@code path} with {@code params} and combines them into one list document: {@code items}, the
     * {@code version} of the first page, and no {@code continue}. A failing page is returned as is.
     */
    static ApiResult listAll(ApiClient client, String path, Map<String, String> params) {
        Map<String, String> query = new LinkedHashMap<>(params);
        ObjectNode items = Json.mapper().createObjectNode();
        ArrayNode all = items.putArray("items");
        Long version = null;
        while (true) {
            ApiResult page = client.send("GET", path + query(query), null);
            if (page.status() < 200 || page.status() >= 300) {
                return page;
            }
            JsonNode node = Json.mapper().readTree(page.body());
            if (version == null) {
                version = node.path("version").asLong();
            }
            node.path("items").forEach(all::add);
            JsonNode next = node.path("continue");
            if (next.isNull() || next.isMissingNode()) {
                break;
            }
            query.put("continue", next.asString());
        }
        items.put("version", version == null ? 0 : version);
        items.putNull("continue");
        return new ApiResult(200, Json.write(items, false));
    }

    /** Parses {@code -p} or {@code -f} for a patch: exactly one of them must be given. */
    static String patchBody(String inline, String file) throws IOException {
        if ((inline == null) == (file == null)) {
            throw new IllegalArgumentException("give exactly one of -p <json> or -f <file|->");
        }
        return inline != null ? inline : readInput(file);
    }

    /** {@code taskplan get <type> <id>}. */
    @Command(name = "get", description = "Get one resource: GET /plans/{plan}/{type}/{id}.")
    public static class Get implements Callable<Integer> {

        @ParentCommand
        TaskplanCommand root;

        @Spec
        CommandSpec spec;

        @Parameters(index = "0", paramLabel = "<type>", description = "Resource type, e.g. task.")
        String type;

        @Parameters(index = "1", paramLabel = "<id>", description = "Resource id.")
        String id;

        @Override
        public Integer call() {
            Context ctx = Context.of(root, spec);
            String canonical;
            try {
                canonical = canonicalId(type, id, LocalDate.now());
            } catch (IllegalArgumentException e) {
                return ctx.emit(ShortIds.invalidProblem(e));
            }
            return ctx.emit(ctx.client().send("GET", resourcePath(ctx.plan(), type, canonical), null));
        }
    }

    /** {@code taskplan list <type> [-l selector] [--field-selector f] [--sort s] [--limit N] [--continue t] [--all-pages]}. */
    @Command(name = "list", description = "List resources: GET /plans/{plan}/{type}.")
    public static class ListCmd implements Callable<Integer> {

        @ParentCommand
        TaskplanCommand root;

        @Spec
        CommandSpec spec;

        @Parameters(
                index = "0",
                arity = "0..1",
                paramLabel = "<type>",
                description = "Resource type, e.g. task. Optional with --view (the view's targetType).")
        String type;

        @Option(
                names = "--view",
                description = "Saved view: GET the view resource and list its targetType with its stored query"
                        + " (selectors, sort and q). Explicit -l, --field-selector and --sort override the view's.")
        String view;

        @Option(
                names = {"-l", "--selector"},
                description = "Label selector, e.g. ready=true,priority=high.")
        String selector;

        @Option(names = "--field-selector", description = "Field selector over system and indexed fields.")
        String fieldSelector;

        @Option(
                names = "--sort",
                description = "Sort keys, comma-separated, '-' for descending: priority,-createdTime.")
        String sort;

        @Option(names = "--limit", description = "Page size (server default 100, maximum 500).")
        Integer limit;

        @Option(names = "--continue", description = "Continue token from a previous page.")
        String continueToken;

        @Option(names = "--all-pages", description = "Follow continue tokens and print all items in one document.")
        boolean allPages;

        @Override
        public Integer call() {
            Context ctx = Context.of(root, spec);
            Map<String, String> params = new LinkedHashMap<>();
            String listType = type;
            if (view != null) {
                ApiResult viewResult = ctx.client().send("GET", resourcePath(ctx.plan(), "view", view), null);
                if (viewResult.status() < 200 || viewResult.status() >= 300) {
                    return ctx.emit(viewResult);
                }
                JsonNode body = Json.mapper().readTree(viewResult.body());
                listType = textOf(body, "targetType");
                if (type != null && !type.equals(listType)) {
                    throw new ParameterException(
                            spec.commandLine(),
                            "view '" + view + "' lists " + listType + ", not " + type + ": drop <type> or pass "
                                    + listType);
                }
                // the view's stored query; explicit flags replace the stored value
                params.put("labelSelector", selector != null ? selector : textOf(body, "labelSelector"));
                params.put("fieldSelector", fieldSelector != null ? fieldSelector : textOf(body, "fieldSelector"));
                params.put("sort", sort != null ? sort : textOf(body, "sort"));
                params.put("q", textOf(body, "q"));
            } else {
                if (type == null) {
                    throw new ParameterException(spec.commandLine(), "missing <type> (or --view <name>)");
                }
                params.put("labelSelector", selector);
                params.put("fieldSelector", fieldSelector);
                params.put("sort", sort);
            }
            params.put("limit", limit == null ? null : limit.toString());
            params.put("continue", continueToken);
            String path = resourcePath(ctx.plan(), listType, null);
            ApiResult result = allPages
                    ? listAll(ctx.client(), path, params)
                    : ctx.client().send("GET", path + query(params), null);
            return ctx.emit(result);
        }
    }

    /**
     * {@code taskplan create <type> -f <file|->}: POST /plans/{plan}/{type}. Without {@code -f} it is the task shortcut
     * {@code taskplan create [task] --title T ...}: the flags become a {@code task} body (see {@link TaskDraft}) and the
     * POST carries an auto-generated {@code Idempotency-Key}, reused when the request is retried after a network error.
     */
    @Command(
            name = "create",
            description = "Create a resource from JSON (-f), or a task from flags: POST /plans/{plan}/{type}.")
    public static class Create implements Callable<Integer> {

        /** Retries after a network error, with the same Idempotency-Key. */
        static final int NETWORK_RETRIES = 1;

        @ParentCommand
        TaskplanCommand root;

        @Spec
        CommandSpec spec;

        @Parameters(
                index = "0",
                arity = "0..1",
                paramLabel = "<type>",
                description = "Resource type, e.g. task (default).")
        String type;

        @Option(
                names = {"-f", "--file"},
                paramLabel = "<file|->",
                description = "JSON body from a file, or - for stdin. Replaces the task flags.")
        String file;

        @Option(names = "--title", description = "Task title (required for a task).")
        String title;

        @Option(
                names = {"--spec", "--desc"},
                paramLabel = "<text|->",
                description = "Task spec; - reads stdin.")
        String specText;

        @Option(
                names = {"--kind", "--type"},
                paramLabel = "<kind>",
                description = "Task kind: bug, feature, task or epic.")
        String kind;

        @Option(names = "--priority", paramLabel = "0-4", description = "Priority, 0 (highest) to 4.")
        Integer priority;

        @Option(names = "--parent", paramLabel = "<id>", description = "Parent task id (short forms accepted).")
        String parent;

        @Option(
                names = "--blocked-by",
                paramLabel = "<id>",
                description = "Task id this one is blocked by; repeatable.")
        List<String> blockedBy;

        @Option(
                names = "--discovered-from",
                paramLabel = "<id>",
                description = "Task id this one was found while working on.")
        String discoveredFrom;

        @Option(names = "--label", paramLabel = "k=v", description = "Label; repeatable.")
        List<String> labels;

        @Option(names = "--preprompt", paramLabel = "<text|->", description = "Preprompt for the agent; - reads stdin.")
        String preprompt;

        @Option(
                names = "--context-command",
                paramLabel = "<cmd>",
                description = "Command whose output is context for the agent; repeatable.")
        List<String> contextCommands;

        @Option(
                names = "--shell-command",
                paramLabel = "<cmd|->",
                description = "Command a runner executes for the task (privileged); - reads stdin.")
        String shellCommand;

        @Option(names = "--status", paramLabel = "backlog|unstarted", description = "Initial status.")
        String status;

        @Option(names = "--size", paramLabel = "<S|M|...|points>", description = "Size: XS, S, M, L, XL or a number.")
        String size;

        @Option(
                names = "--estimate",
                paramLabel = "<PT2H>",
                description = "Estimated duration as an ISO-8601 duration.")
        String estimate;

        @Override
        public Integer call() {
            Context ctx = Context.of(root, spec);
            if (file != null) {
                if (type == null) {
                    return ctx.emit(invalidInput("create -f needs a resource type"));
                }
                String body;
                try {
                    body = readInput(file);
                } catch (IOException e) {
                    return ctx.emit(invalidInput("cannot read " + file + ": " + e.getMessage()));
                }
                return ctx.emit(ctx.client().send("POST", resourcePath(ctx.plan(), type, null), body));
            }
            if (type != null && !"task".equals(type)) {
                return ctx.emit(invalidInput("without -f, create takes flags for a task; use -f for " + type));
            }
            if (title == null) {
                return ctx.emit(invalidInput("--title is required (or give -f <file|->)"));
            }
            return ctx.emit(createTask(ctx));
        }

        /** Builds the task body from the flags and POSTs it, retrying a network failure once with the same key. */
        private ApiResult createTask(Context ctx) {
            String body;
            try {
                if (labels != null) {
                    TaskDraft.parseLabels(labels);
                }
            } catch (IllegalArgumentException e) {
                return invalidInput(e.getMessage());
            }
            try {
                LocalDate today = LocalDate.now();
                String canonicalParent = parent == null ? null : canonicalId("task", parent, today);
                List<String> canonicalBlockedBy = null;
                if (blockedBy != null) {
                    canonicalBlockedBy = new ArrayList<>();
                    for (String id : blockedBy) {
                        canonicalBlockedBy.add(canonicalId("task", id, today));
                    }
                }
                String canonicalDiscovered = discoveredFrom == null ? null : canonicalId("task", discoveredFrom, today);
                body = new TaskDraft(
                                title,
                                readTextOrStdin(specText),
                                kind,
                                priority,
                                canonicalParent,
                                canonicalBlockedBy,
                                canonicalDiscovered,
                                labels,
                                readTextOrStdin(preprompt),
                                contextCommands,
                                readTextOrStdin(shellCommand),
                                status,
                                size,
                                estimate)
                        .toBody()
                        .toString();
            } catch (IllegalArgumentException e) {
                return ShortIds.invalidProblem(e);
            } catch (IOException e) {
                return invalidInput("cannot read stdin: " + e.getMessage());
            }
            String path = resourcePath(ctx.plan(), "task", null);
            Map<String, String> headers =
                    Map.of("Idempotency-Key", UUID.randomUUID().toString());
            ApiResult result = null;
            for (int attempt = 0; attempt <= NETWORK_RETRIES; attempt++) {
                result = ctx.client().send("POST", path, body, "application/json", headers);
                if (result.status() != ApiResult.NO_RESPONSE) {
                    break;
                }
            }
            return result;
        }

        /** {@code -} reads stdin; any other value is the text itself; null stays null. */
        private static String readTextOrStdin(String value) throws IOException {
            return "-".equals(value) ? readInput("-") : value;
        }
    }

    /**
     * {@code taskplan apply <type> <id> -f <file|->}: replaces the resource with the body (PUT with its {@code version}), or
     * creates it (POST) when it does not exist. The version is the body's own, or the one the server has now.
     */
    @Command(
            name = "apply",
            description = "Create or replace a resource from JSON: PUT with version, or POST when missing.")
    public static class Apply implements Callable<Integer> {

        @ParentCommand
        TaskplanCommand root;

        @Spec
        CommandSpec spec;

        @Parameters(index = "0", paramLabel = "<type>", description = "Resource type, e.g. task.")
        String type;

        @Parameters(index = "1", paramLabel = "<id>", description = "Resource id.")
        String id;

        @Option(
                names = {"-f", "--file"},
                required = true,
                paramLabel = "<file|->",
                description = "JSON body from a file, or - for stdin.")
        String file;

        @Override
        public Integer call() {
            Context ctx = Context.of(root, spec);
            String canonical;
            String text;
            ObjectNode body;
            try {
                canonical = canonicalId(type, id, LocalDate.now());
            } catch (IllegalArgumentException e) {
                return ctx.emit(ShortIds.invalidProblem(e));
            }
            try {
                text = readInput(file);
                JsonNode parsed = Json.mapper().readTree(text);
                if (!parsed.isObject()) {
                    return ctx.emit(invalidInput("the body must be a JSON object"));
                }
                body = (ObjectNode) parsed;
            } catch (IOException | RuntimeException e) {
                return ctx.emit(invalidInput("cannot read a JSON object from " + file + ": " + e.getMessage()));
            }
            String path = resourcePath(ctx.plan(), type, canonical);
            ApiResult current = ctx.client().send("GET", path, null);
            if (current.status() == 404) {
                body.remove("version");
                return ctx.emit(
                        ctx.client().send("POST", resourcePath(ctx.plan(), type, null), Json.write(body, false)));
            }
            if (current.status() < 200 || current.status() >= 300) {
                return ctx.emit(current);
            }
            if (!body.has("version")) {
                body.put(
                        "version",
                        Json.mapper().readTree(current.body()).path("version").asLong());
            }
            return ctx.emit(ctx.client().send("PUT", path, Json.write(body, false)));
        }
    }

    /** {@code taskplan patch <type> <id> (-p <json> | -f <file|->) [--if-match V]}: merge-patch. */
    @Command(name = "patch", description = "Merge-patch a resource: PATCH with application/merge-patch+json.")
    public static class Patch implements Callable<Integer> {

        @ParentCommand
        TaskplanCommand root;

        @Spec
        CommandSpec spec;

        @Parameters(index = "0", paramLabel = "<type>", description = "Resource type, e.g. task.")
        String type;

        @Parameters(index = "1", paramLabel = "<id>", description = "Resource id.")
        String id;

        @Option(
                names = {"-p", "--patch"},
                paramLabel = "<json>",
                description = "Merge-patch document inline.")
        String inline;

        @Option(
                names = {"-f", "--file"},
                paramLabel = "<file|->",
                description = "Merge-patch document from a file, or - for stdin.")
        String file;

        @Option(
                names = "--if-match",
                paramLabel = "<version>",
                description = "Apply only if the version still matches.")
        String ifMatch;

        @Override
        public Integer call() {
            Context ctx = Context.of(root, spec);
            String canonical;
            String body;
            try {
                canonical = canonicalId(type, id, LocalDate.now());
            } catch (IllegalArgumentException e) {
                return ctx.emit(ShortIds.invalidProblem(e));
            }
            try {
                body = patchBody(inline, file);
            } catch (IOException | IllegalArgumentException e) {
                return ctx.emit(invalidInput(e.getMessage()));
            }
            Map<String, String> headers = ifMatch == null ? Map.of() : Map.of("If-Match", "\"" + ifMatch + "\"");
            return ctx.emit(
                    ctx.client().send("PATCH", resourcePath(ctx.plan(), type, canonical), body, MERGE_PATCH, headers));
        }
    }

    /**
     * {@code taskplan delete <type> <id> [--propagation background|orphan] [--force]}: DELETE /plans/{plan}/{type}/{id}.
     * While finalizers remain the server answers 202 with the resource and its {@code deletionTime}, which is printed. A
     * busy workspace is refused with 409 {@code busy} unless {@code --force} (admin role).
     */
    @Command(name = "delete", description = "Delete a resource: DELETE /plans/{plan}/{type}/{id}.")
    public static class Delete implements Callable<Integer> {

        @ParentCommand
        TaskplanCommand root;

        @Spec
        CommandSpec spec;

        @Parameters(index = "0", paramLabel = "<type>", description = "Resource type, e.g. task.")
        String type;

        @Parameters(index = "1", paramLabel = "<id>", description = "Resource id.")
        String id;

        @Option(
                names = "--propagation",
                paramLabel = "<mode>",
                description = "For owned resources: background (default, delete them) or orphan (keep them).")
        String propagation;

        @Option(names = "--force", description = "Delete a busy workspace (needs the admin role).")
        boolean force;

        @Override
        public Integer call() {
            Context ctx = Context.of(root, spec);
            String canonical;
            try {
                canonical = canonicalId(type, id, LocalDate.now());
            } catch (IllegalArgumentException e) {
                return ctx.emit(ShortIds.invalidProblem(e));
            }
            Map<String, String> params = new LinkedHashMap<>();
            params.put("propagation", propagation);
            params.put("force", force ? "true" : null);
            String path = resourcePath(ctx.plan(), type, canonical) + query(params);
            return ctx.emit(ctx.client().send("DELETE", path, null), true);
        }
    }

    /**
     * {@code taskplan watch <type> [id] [-l selector] [--field-selector f] [--since-version N] [--relist]}: streams the
     * changes as NDJSON until interrupted. After a dropped connection it resumes from the last version it has seen. On
     * {@code 410 Gone} (the version was compacted) it exits, or with {@code --relist} lists again and resumes from that
     * list's version, printing the listed objects as {@code ADDED} events. An {@code ERROR} event or any other HTTP error
     * ends the watch with the matching exit code.
     */
    @Command(name = "watch", description = "Stream changes of a type as NDJSON; resumes after a dropped connection.")
    public static class Watch implements Callable<Integer> {

        @ParentCommand
        TaskplanCommand root;

        @Spec
        CommandSpec spec;

        @Parameters(index = "0", paramLabel = "<type>", description = "Resource type, e.g. task.")
        String type;

        @Parameters(index = "1", arity = "0..1", paramLabel = "[<id>]", description = "Watch only this id.")
        String id;

        @Option(
                names = {"-l", "--selector"},
                description = "Label selector.")
        String selector;

        @Option(names = "--field-selector", description = "Field selector over system and indexed fields.")
        String fieldSelector;

        @Option(names = "--since-version", paramLabel = "<N>", description = "Deliver changes after version N.")
        Long sinceVersion;

        @Option(names = "--relist", description = "On 410 Gone, relist and resume instead of exiting.")
        boolean relist;

        @Override
        public Integer call() {
            Context ctx = Context.of(root, spec);
            String canonical;
            try {
                canonical = id == null ? null : canonicalId(type, id, LocalDate.now());
            } catch (IllegalArgumentException e) {
                return ctx.emit(ShortIds.invalidProblem(e));
            }
            String path = resourcePath(ctx.plan(), type, null);
            String fields = canonical == null ? fieldSelector : joinSelectors(fieldSelector, "id=" + canonical);
            Map<String, String> selectors = new LinkedHashMap<>();
            selectors.put("labelSelector", selector);
            selectors.put("fieldSelector", fields);

            Long since = sinceVersion;
            while (true) {
                Map<String, String> params = new LinkedHashMap<>();
                params.put("watch", "true");
                params.putAll(selectors);
                params.put("sinceVersion", since == null ? null : since.toString());

                StreamState state =
                        new StreamState(since, ctx.spec().commandLine().getOut());
                ApiResult result = ctx.client().stream(path + query(params), state::onLine);
                since = state.lastVersion;
                if (state.errorStatus != null) {
                    if (state.errorStatus == 410 && relist) {
                        since = relist(ctx, path, selectors);
                        if (since == null) {
                            return ExitCodes.UNAVAILABLE;
                        }
                        continue;
                    }
                    return ExitCodes.of(new ApiResult(state.errorStatus, ""), false);
                }
                if (result.status() >= 200 && result.status() < 300 || result.status() == ApiResult.NO_RESPONSE) {
                    // The server ended the stream, or the connection dropped: resume from the last version seen.
                    if (!pause()) {
                        return ExitCodes.UNAVAILABLE;
                    }
                    continue;
                }
                if (result.status() == 410 && relist) {
                    since = relist(ctx, path, selectors);
                    if (since == null) {
                        return ExitCodes.UNAVAILABLE;
                    }
                    continue;
                }
                return ctx.emit(result);
            }
        }

        /** Lists again and prints the objects as ADDED events; returns the list version to resume from, or null on failure. */
        private Long relist(Context ctx, String path, Map<String, String> selectors) {
            ApiResult listed = listAll(ctx.client(), path, selectors);
            if (listed.status() < 200 || listed.status() >= 300) {
                ctx.emit(listed);
                return null;
            }
            JsonNode list = Json.mapper().readTree(listed.body());
            long version = list.path("version").asLong();
            PrintWriter out = ctx.spec().commandLine().getOut();
            for (JsonNode item : list.path("items")) {
                ObjectNode event = Json.mapper().createObjectNode();
                event.put("event", "ADDED");
                event.put("version", version);
                event.set("object", item);
                out.println(Json.write(event, false));
            }
            out.flush();
            return version;
        }

        private static boolean pause() {
            try {
                Thread.sleep(RECONNECT_DELAY_MILLIS);
                return true;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        }

        private static String joinSelectors(String existing, String extra) {
            return existing == null || existing.isBlank() ? extra : existing + "," + extra;
        }
    }

    /**
     * Per-connection state of a watch: each line is echoed to stdout as received, the last version seen is kept for resuming,
     * and an {@code ERROR} event records its HTTP status (the client cannot resume after one).
     */
    private static final class StreamState {

        private static final TypeReference<Map<String, Object>> OBJECT = new TypeReference<>() {};

        Long lastVersion;
        Integer errorStatus;
        private final PrintWriter out;

        StreamState(Long lastVersion, PrintWriter out) {
            this.lastVersion = lastVersion;
            this.out = out;
        }

        void onLine(String line) {
            out.println(line);
            out.flush();
            Map<String, Object> event;
            try {
                event = Json.mapper().readValue(line, OBJECT);
            } catch (RuntimeException e) {
                return; // not an event this client understands: passed through as received
            }
            if ("ERROR".equals(event.get("event"))) {
                Object status = event.get("error") instanceof Map<?, ?> err ? err.get("status") : null;
                errorStatus = status instanceof Number n ? n.intValue() : 500;
            } else if (event.get("version") instanceof Number version) {
                lastVersion = version.longValue();
            }
        }
    }
}
