package org.taskplan.cli.cmd;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import org.taskplan.cli.client.ApiResult;
import org.taskplan.cli.importer.BeadsImport;
import org.taskplan.cli.importer.LinearImport;
import org.taskplan.cli.tracker.LinearClient;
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
 * {@code taskplan import linear --team <key> [--dry-run] [--input <file|->] [--save-bundles <file>]} into {@code --plan}: lists
 * the issues of a Linear team through the GraphQL API and creates them as tasks, with their comments, parents, blockers and
 * relations (PRD.md, Migration and import, Linear column). The mapping is documented in {@link LinearImport}.
 *
 * <p>The credential is the personal API key in {@code TASKPLAN_LINEAR_TOKEN}. {@code --input} reads bundles recorded earlier, with
 * no network; {@code --save-bundles} writes the bundles fetched in this run, so the run can be replayed. A re-run creates nothing
 * twice (the native import's idempotency); a failed request stops the run and is reported.
 */
@Command(
        name = "linear",
        description =
                "Import the issues of a Linear team into --plan: tasks, comments, parents, blockers and relations.")
public class LinearImportCommand implements Callable<Integer> {

    /** Environment variable holding the Linear personal API key. */
    static final String TOKEN_ENV = "TASKPLAN_LINEAR_TOKEN";

    @ParentCommand
    ImportCommand parent;

    @Spec
    CommandSpec spec;

    @Option(
            names = "--team",
            paramLabel = "<key>",
            description = "Linear team key whose issues are imported, for example ENG (required unless --input).")
    String team;

    @Option(
            names = "--input",
            paramLabel = "<file|->",
            description = "Recorded bundles (JSON Lines, see --save-bundles) instead of the API: no network.")
    String input;

    @Option(
            names = "--save-bundles",
            paramLabel = "<file>",
            description = "Also write the bundles fetched in this run, as a recording for --input.")
    String saveBundles;

    @Option(names = "--dry-run", description = "Map and validate the issues, and report them, without writing.")
    boolean dryRun;

    @Override
    public Integer call() {
        ResourceVerbs.Context ctx = ResourceVerbs.Context.of(parent.root, spec);
        if (input == null && team == null) {
            return ctx.emit(ResourceVerbs.invalidInput("give --team, or --input with recorded bundles"));
        }
        String token = null;
        if (input == null) {
            token = token(System.getenv());
            if (token == null) {
                return ctx.emit(ResourceVerbs.invalidInput("no Linear token: set " + TOKEN_ENV));
            }
        }
        List<JsonNode> bundles;
        try {
            bundles = input != null ? LinearImport.parse(ResourceVerbs.readInput(input)) : fetch(token);
        } catch (IllegalArgumentException e) {
            return ctx.emit(ResourceVerbs.invalidInput(e.getMessage()));
        } catch (IOException e) {
            return ctx.emit(
                    input != null
                            ? ResourceVerbs.invalidInput("cannot read " + input + ": " + e.getMessage())
                            : unavailable(e.getMessage()));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return ctx.emit(unavailable("interrupted"));
        } catch (RuntimeException e) {
            return ctx.emit(unavailable("unreadable answer: " + e.getMessage()));
        }
        if (saveBundles != null && input == null) {
            try {
                Files.writeString(Path.of(saveBundles), toJsonLines(bundles), StandardCharsets.UTF_8);
            } catch (IOException e) {
                return ctx.emit(ResourceVerbs.invalidInput("cannot write " + saveBundles + ": " + e.getMessage()));
            }
        }
        BeadsImport.Converted converted;
        try {
            converted = LinearImport.convert(bundles);
        } catch (IllegalArgumentException e) {
            return ctx.emit(ResourceVerbs.invalidInput(e.getMessage()));
        }
        if (dryRun) {
            return ctx.emit(new ApiResult(200, Json.write(dryRunReport(ctx.plan(), converted), false)));
        }
        return new ImportCommand.Run(ctx, false, LinearImport.ORIGIN, converted.dropped()).execute(converted.lines());
    }

    /** A failure that reached no usable answer from Linear: a problem document with the unavailable exit code. */
    private static ApiResult unavailable(String detail) {
        return ApiResult.localProblem(
                ApiResult.NO_RESPONSE, 503, "linear-unavailable", "Linear unavailable", "Linear: " + detail);
    }

    /** Lists the team's issues and fetches each one's comments. */
    private List<JsonNode> fetch(String token) throws IOException, InterruptedException {
        LinearClient client = LinearClient.http(token);
        List<JsonNode> bundles = new ArrayList<>();
        for (JsonNode issue : client.issues(team)) {
            bundles.add(client.bundle(issue));
        }
        return bundles;
    }

    /** The token from the environment, or null when it is missing or blank. */
    static String token(Map<String, String> env) {
        String token = env.get(TOKEN_ENV);
        return token == null || token.isBlank() ? null : token.strip();
    }

    private static String toJsonLines(List<JsonNode> bundles) {
        StringBuilder out = new StringBuilder();
        for (JsonNode bundle : bundles) {
            out.append(Json.write(bundle, false)).append('\n');
        }
        return out.toString();
    }

    /** What a real run would do: counts per type and the dropped fields, with nothing sent to the server. */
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
