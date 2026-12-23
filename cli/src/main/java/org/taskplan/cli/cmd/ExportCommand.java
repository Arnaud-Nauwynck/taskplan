package org.taskplan.cli.cmd;

import java.io.PrintWriter;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import org.taskplan.cli.TaskplanCommand;
import org.taskplan.cli.client.ApiResult;
import org.taskplan.cli.client.ExitCodes;
import org.taskplan.cli.importer.Jsonl;
import org.taskplan.client.Json;
import picocli.CommandLine.Command;
import picocli.CommandLine.Model.CommandSpec;
import picocli.CommandLine.Option;
import picocli.CommandLine.ParentCommand;
import picocli.CommandLine.Spec;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * {@code taskplan export [--types t,...] [--include-subplans]}: writes the resources of {@code --plan} to stdout as JSON
 * Lines, one resource per line, ordered by type dependency and then creation time. Each line is the envelope (without
 * {@code version}, {@code createdBy} and {@code updatedBy}) followed by the body fields; comments follow their task.
 *
 * <p>Objects inherited from ancestor plans are not exported: each plan exports only its own objects.
 */
@Command(
        name = "export",
        description = "Export resources as JSON Lines to stdout: GET /plans/{plan}/{type} for each type.")
public class ExportCommand implements Callable<Integer> {

    @ParentCommand
    TaskplanCommand root;

    @Spec
    CommandSpec spec;

    @Option(
            names = "--types",
            split = ",",
            paramLabel = "<type,...>",
            description = "Types to export (default: task,comment).")
    List<String> types;

    @Option(
            names = "--include-subplans",
            description = "Also export every sub-plan of --plan (plans whose path starts with it and a dot).")
    boolean includeSubplans;

    @Override
    public Integer call() {
        ResourceVerbs.Context ctx = ResourceVerbs.Context.of(root, spec);
        List<String> wanted = types == null || types.isEmpty() ? Jsonl.DEFAULT_TYPES : types;
        if (wanted.stream().anyMatch(t -> t == null || t.isBlank())) {
            return ctx.emit(ResourceVerbs.invalidInput("--types needs non-empty type names"));
        }
        List<String> plans = List.of(ctx.plan());
        if (includeSubplans) {
            ApiResult listed = ResourceVerbs.listAll(ctx.client(), "/plans", Map.of());
            if (listed.status() < 200 || listed.status() >= 300) {
                return ctx.emit(listed);
            }
            plans = planPaths(listed.body(), ctx.plan());
        }

        List<ObjectNode> lines = new ArrayList<>();
        List<String> order = Jsonl.typeOrder(wanted);
        for (String plan : plans) {
            for (String type : order) {
                Map<String, String> params = new LinkedHashMap<>();
                params.put("inherit", "false");
                ApiResult listed =
                        ResourceVerbs.listAll(ctx.client(), ResourceVerbs.resourcePath(plan, type, null), params);
                if (listed.status() < 200 || listed.status() >= 300) {
                    return ctx.emit(listed);
                }
                for (JsonNode item : Json.mapper().readTree(listed.body()).path("items")) {
                    lines.add(Jsonl.exportLine(item));
                }
            }
        }
        lines.sort(Comparator.comparingInt(
                        (ObjectNode line) -> order.indexOf(line.get("type").asString()))
                .thenComparing(line -> Instant.parse(line.get("createdTime").asString()))
                .thenComparing(line -> line.get("plan").asString())
                .thenComparing(line -> line.get("id").asString()));

        PrintWriter out = spec.commandLine().getOut();
        for (ObjectNode line : lines) {
            out.print(Json.write(line, false));
            out.print('\n');
        }
        out.flush();
        return ExitCodes.OK;
    }

    /** The plan itself and every plan below it, from a plan list document. */
    static List<String> planPaths(String listBody, String plan) {
        List<String> out = new ArrayList<>();
        String prefix = plan + ".";
        for (JsonNode item : Json.mapper().readTree(listBody).path("items")) {
            String id = item.path("id").asString();
            if (id.equals(plan) || id.startsWith(prefix)) {
                out.add(id);
            }
        }
        return out;
    }
}
