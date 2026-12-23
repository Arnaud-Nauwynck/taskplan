package org.taskplan.cli.cmd;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import org.taskplan.cli.TaskplanCommand;
import org.taskplan.cli.client.ApiClient;
import org.taskplan.cli.client.ApiResult;
import org.taskplan.cli.importer.Jsonl;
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
 * {@code taskplan import -f <file|-> [--keep-ids|--new-ids]} into {@code --plan}: reads a JSON Lines file written by
 * {@code export} and creates its resources through the public API.
 *
 * <p>Two passes, as PRD.md specifies. Pass 1 creates every resource in dependency order, with the references whose targets
 * are already created. Pass 2 patches the references that were still missing (forward references, such as a
 * {@code blockedBy} to a later task). A reference whose target is not in the file is dropped and reported.
 *
 * <p>Idempotent: before a resource is created, the target plan is listed for the copy labelled with its source id. A copy
 * that exists is skipped and its id reused, so a re-run creates nothing twice and a failed run can be resumed.
 */
@Command(
        name = "import",
        description = "Import a JSON Lines export into --plan: new ids, references rewritten, idempotent.",
        subcommands = {
            BeadsImportCommand.class,
            GitHubImportCommand.class,
            JiraImportCommand.class,
            LinearImportCommand.class
        })
public class ImportCommand implements Callable<Integer> {

    private static final String MERGE_PATCH = "application/merge-patch+json";

    @ParentCommand
    TaskplanCommand root;

    @Spec
    CommandSpec spec;

    // Not required by picocli: a required option of this command would also be checked when the beads subcommand runs.
    @Option(
            names = {"-f", "--file"},
            paramLabel = "<file|->",
            description = "JSON Lines file to import, or - for stdin (required unless a subcommand is given).")
    String file;

    @Option(
            names = "--keep-ids",
            description =
                    "Keep the source ids. Only for types with name ids: task and comment ids are server-generated.")
    boolean keepIds;

    @Option(names = "--new-ids", description = "Create new ids for every resource (the default).")
    boolean newIds;

    @Override
    public Integer call() {
        ResourceVerbs.Context ctx = ResourceVerbs.Context.of(root, spec);
        if (file == null) {
            return ctx.emit(ResourceVerbs.invalidInput("missing -f <file|->"));
        }
        if (keepIds && newIds) {
            return ctx.emit(ResourceVerbs.invalidInput("give at most one of --keep-ids and --new-ids"));
        }
        String text;
        try {
            text = ResourceVerbs.readInput(file);
        } catch (IOException e) {
            return ctx.emit(ResourceVerbs.invalidInput("cannot read " + file + ": " + e.getMessage()));
        }
        List<JsonNode> lines;
        try {
            lines = parseLines(text);
        } catch (IllegalArgumentException e) {
            return ctx.emit(ResourceVerbs.invalidInput(e.getMessage()));
        }
        Set<String> types = new LinkedHashSet<>();
        lines.forEach(line -> types.add(line.get("type").asString()));
        if (keepIds) {
            for (String type : types) {
                if (Jsonl.DAY_ID_TYPES.contains(type)) {
                    return ctx.emit(ResourceVerbs.invalidInput(
                            "--keep-ids cannot apply to " + type + ": its ids are server-generated"));
                }
            }
        }
        // A stable sort: resources keep their file order within a type.
        List<String> order = Jsonl.typeOrder(types);
        lines.sort(
                Comparator.comparingInt(line -> order.indexOf(line.get("type").asString())));
        return new Run(ctx, keepIds, Jsonl.ORIGIN_VALUE, List.of()).execute(lines);
    }

    /** One non-blank line per resource; each must be a JSON object with string {@code type} and {@code id}. */
    static List<JsonNode> parseLines(String text) {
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
                    || !node.path("type").isString()
                    || !node.path("id").isString()) {
                throw new IllegalArgumentException("line " + number + ": a resource needs string fields type and id");
            }
            String id = node.get("id").asString();
            if (!Jsonl.isLabelValue(id)) {
                throw new IllegalArgumentException(
                        "line " + number + ": id '" + id + "' cannot be kept as the origin-id label value");
            }
            out.add(node);
        }
        return out;
    }

    /** The state of one import: the id map, and what has to be patched in pass 2. */
    static final class Run {
        private final ResourceVerbs.Context ctx;
        private final ApiClient client;
        private final boolean keepIds;
        private final String plan;
        private final String origin;
        private final List<ObjectNode> droppedBeforeWrite;
        private final Map<String, String> ids = new LinkedHashMap<>();
        private final List<Pending> pending = new ArrayList<>();
        private int created;
        private int skipped;

        /**
         * @param origin the system the lines come from, kept as label {@code origin} with the source id in {@code origin-id}
         * @param droppedBeforeWrite fields the caller already dropped while mapping the source; listed in the report
         */
        Run(ResourceVerbs.Context ctx, boolean keepIds, String origin, List<ObjectNode> droppedBeforeWrite) {
            this.ctx = ctx;
            this.client = ctx.client();
            this.keepIds = keepIds;
            this.plan = ctx.plan();
            this.origin = origin;
            this.droppedBeforeWrite = droppedBeforeWrite;
        }

        /** A resource created or found in pass 1, with its references still to patch. */
        private record Pending(String type, String sourceId, String targetId, JsonNode line, List<String> deferred) {}

        int execute(List<JsonNode> lines) {
            for (JsonNode line : lines) {
                ApiResult failed = createOne(line);
                if (failed != null) {
                    return ctx.emit(failed);
                }
            }
            ObjectNode report = Json.mapper().createObjectNode();
            ArrayNode dropped = report.putArray("dropped");
            droppedBeforeWrite.forEach(dropped::add);
            int patched = 0;
            for (Pending item : pending) {
                if (item.deferred().isEmpty()) {
                    continue;
                }
                ObjectNode patch = Json.mapper().createObjectNode();
                for (String field : item.deferred()) {
                    Jsonl.Ref ref = Jsonl.refOf(item.type(), field).orElseThrow();
                    JsonNode value = item.line().get(field);
                    if (ref.many()) {
                        ArrayNode list = patch.putArray(field);
                        for (JsonNode target : value) {
                            String newId = ids.get(Jsonl.key(ref.targetType(), target.asString()));
                            if (newId == null) {
                                dropped.addObject()
                                        .put("from", Jsonl.key(item.type(), item.sourceId()))
                                        .put("field", field)
                                        .put("to", target.asString());
                            } else {
                                list.add(newId);
                            }
                        }
                    } else {
                        String target = value.asString();
                        String newId = ids.get(Jsonl.key(ref.targetType(), target));
                        if (newId == null) {
                            dropped.addObject()
                                    .put("from", Jsonl.key(item.type(), item.sourceId()))
                                    .put("field", field)
                                    .put("to", target);
                            patch.putNull(field);
                        } else {
                            patch.put(field, newId);
                        }
                    }
                }
                String path = ResourceVerbs.resourcePath(plan, item.type(), item.targetId());
                ApiResult result = client.send("PATCH", path, Json.write(patch, false), MERGE_PATCH);
                if (result.status() < 200 || result.status() >= 300) {
                    return ctx.emit(result);
                }
                patched++;
            }
            report.put("plan", plan);
            report.put("created", created);
            report.put("skipped", skipped);
            report.put("patched", patched);
            ObjectNode idMap = report.putObject("ids");
            ids.forEach(idMap::put);
            return ctx.emit(new ApiResult(200, Json.write(report, false)));
        }

        /** Pass 1 for one line: the existing copy if there is one, otherwise a POST. Returns a failure to stop at. */
        private ApiResult createOne(JsonNode line) {
            String type = line.get("type").asString();
            String sourceId = line.get("id").asString();
            Map<String, String> query = new LinkedHashMap<>();
            query.put("labelSelector", Jsonl.originSelector(origin, sourceId));
            query.put("inherit", "false");
            ApiResult found =
                    client.send("GET", ResourceVerbs.resourcePath(plan, type, null) + ResourceVerbs.query(query), null);
            if (found.status() < 200 || found.status() >= 300) {
                return found;
            }
            JsonNode items = Json.mapper().readTree(found.body()).path("items");
            if (!items.isEmpty()) {
                String targetId = items.get(0).get("id").asString();
                ids.put(Jsonl.key(type, sourceId), targetId);
                skipped++;
                pending.add(new Pending(type, sourceId, targetId, line, Jsonl.resolve(type, line, ids).deferred));
                return null;
            }

            Jsonl.Resolved resolved = Jsonl.resolve(type, line, ids);
            ObjectNode body = resolved.body;
            body.set("labels", labels(line, origin));
            if (line.hasNonNull("expireTime")) {
                body.set("expireTime", line.get("expireTime"));
            }
            if (keepIds) {
                body.put("id", sourceId);
            }
            ApiResult result =
                    client.send("POST", ResourceVerbs.resourcePath(plan, type, null), Json.write(body, false));
            if (result.status() < 200 || result.status() >= 300) {
                return result;
            }
            String targetId = Json.mapper().readTree(result.body()).path("id").asString();
            ids.put(Jsonl.key(type, sourceId), targetId);
            created++;
            pending.add(new Pending(type, sourceId, targetId, line, resolved.deferred));
            return null;
        }

        /** The source labels with the origin labels set (they replace any origin label of the source). */
        private static ObjectNode labels(JsonNode line, String origin) {
            ObjectNode labels = Json.mapper().createObjectNode();
            JsonNode source = line.get("labels");
            if (source != null && source.isObject()) {
                for (String name : source.propertyNames()) {
                    labels.put(name, source.get(name).asString());
                }
            }
            labels.put(Jsonl.ORIGIN_LABEL, origin);
            labels.put(Jsonl.ORIGIN_ID_LABEL, line.get("id").asString());
            return labels;
        }
    }
}
