package org.taskplan.cli.cmd;

import java.io.IOException;
import java.util.List;
import java.util.concurrent.Callable;
import org.taskplan.cli.client.ApiResult;
import org.taskplan.cli.importer.BeadsImport;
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
 * {@code taskplan import beads -f <file|-> [--dry-run]} into {@code --plan}: reads a {@code bd export} file (Beads JSON
 * Lines, PRD.md, Migration and import) and creates its issues as tasks and its comments as comments.
 *
 * <p>The mapping is {@link BeadsImport}; the write is the native import's {@link ImportCommand.Run}, so ids are new, the
 * original id is kept as label {@code origin=beads} with {@code origin-id}, and a re-run creates nothing twice.
 */
@Command(
        name = "beads",
        description = "Import a bd export (Beads JSON Lines) into --plan: issues become tasks, idempotent.")
public class BeadsImportCommand implements Callable<Integer> {

    @ParentCommand
    ImportCommand parent;

    @Spec
    CommandSpec spec;

    @Option(
            names = {"-f", "--file"},
            required = true,
            paramLabel = "<file|->",
            description = "Output of bd export (JSON Lines), or - for stdin.")
    String file;

    @Option(names = "--dry-run", description = "Map and validate the file, and report it, without writing.")
    boolean dryRun;

    @Override
    public Integer call() {
        ResourceVerbs.Context ctx = ResourceVerbs.Context.of(parent.root, spec);
        String text;
        try {
            text = ResourceVerbs.readInput(file);
        } catch (IOException e) {
            return ctx.emit(ResourceVerbs.invalidInput("cannot read " + file + ": " + e.getMessage()));
        }
        BeadsImport.Converted converted;
        try {
            converted = BeadsImport.convert(BeadsImport.parse(text));
        } catch (IllegalArgumentException e) {
            return ctx.emit(ResourceVerbs.invalidInput(e.getMessage()));
        }
        if (dryRun) {
            return ctx.emit(new ApiResult(200, Json.write(dryRunReport(ctx.plan(), converted), false)));
        }
        return new ImportCommand.Run(ctx, false, BeadsImport.ORIGIN, converted.dropped()).execute(converted.lines());
    }

    /** What a real run would do: the counts per type and the dropped fields, with nothing sent to the server. */
    private static ObjectNode dryRunReport(String plan, BeadsImport.Converted converted) {
        ObjectNode report = Json.mapper().createObjectNode();
        report.put("plan", plan);
        report.put("dryRun", true);
        List<JsonNode> lines = converted.lines();
        report.put(
                "tasks",
                lines.stream()
                        .filter(l -> "task".equals(l.get("type").asString()))
                        .count());
        report.put(
                "comments",
                lines.stream()
                        .filter(l -> "comment".equals(l.get("type").asString()))
                        .count());
        ArrayNode dropped = report.putArray("dropped");
        converted.dropped().forEach(dropped::add);
        return report;
    }
}
