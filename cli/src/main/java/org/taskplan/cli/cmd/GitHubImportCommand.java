package org.taskplan.cli.cmd;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.TimeUnit;
import org.taskplan.cli.client.ApiResult;
import org.taskplan.cli.importer.BeadsImport;
import org.taskplan.cli.importer.GitHubImport;
import org.taskplan.cli.tracker.GitHubClient;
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
 * {@code taskplan import github --repo owner/repo [--dry-run] [--input <file|->] [--save-bundles <file>] [--api-url U]}
 * into {@code --plan}: lists the repository's issues over the GitHub REST API and creates them as tasks, with their
 * comments, parents and blockers (PRD.md, Migration and import, GitHub column). Pull requests are skipped.
 *
 * <p>The token is {@code TASKPLAN_GITHUB_TOKEN}, else the output of {@code gh auth token}, else anonymous (a low rate limit,
 * reported on stderr). {@code --input} reads bundles recorded earlier, with no network; {@code --save-bundles} writes the
 * bundles fetched in this run, so the same run can be replayed. A re-run creates nothing twice (the native import's
 * idempotency). A failed request stops the run and is reported; a re-run resumes, since issues already imported are
 * skipped.
 */
@Command(
        name = "github",
        description =
                "Import a GitHub repository's issues into --plan: tasks, comments, parents and blockers, idempotent.")
public class GitHubImportCommand implements Callable<Integer> {

    /** Environment variable holding the GitHub token. */
    static final String TOKEN_ENV = "TASKPLAN_GITHUB_TOKEN";

    @ParentCommand
    ImportCommand parent;

    @Spec
    CommandSpec spec;

    @Option(
            names = "--repo",
            required = true,
            paramLabel = "<owner/repo>",
            description = "Repository whose issues are imported.")
    String repo;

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

    @Option(
            names = "--api-url",
            paramLabel = "<url>",
            description = "GitHub API base URL (default " + GitHubClient.DEFAULT_API_URL + ").")
    String apiUrl = GitHubClient.DEFAULT_API_URL;

    @Option(names = "--dry-run", description = "Map and validate the issues, and report them, without writing.")
    boolean dryRun;

    @Override
    public Integer call() {
        ResourceVerbs.Context ctx = ResourceVerbs.Context.of(parent.root, spec);
        List<JsonNode> bundles;
        try {
            bundles = input != null ? readRecorded(input) : fetch();
        } catch (IllegalArgumentException e) {
            return ctx.emit(ResourceVerbs.invalidInput(e.getMessage()));
        } catch (IOException e) {
            return ctx.emit(unavailable(e.getMessage()));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return ctx.emit(unavailable("interrupted"));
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
            converted = GitHubImport.convert(repo, bundles);
        } catch (IllegalArgumentException e) {
            return ctx.emit(ResourceVerbs.invalidInput(e.getMessage()));
        }
        if (dryRun) {
            return ctx.emit(new ApiResult(200, Json.write(dryRunReport(ctx.plan(), converted), false)));
        }
        return new ImportCommand.Run(ctx, false, GitHubImport.ORIGIN, converted.dropped()).execute(converted.lines());
    }

    /** A failure that reached no usable answer from GitHub: a problem document with the unavailable exit code. */
    private static ApiResult unavailable(String detail) {
        return ApiResult.localProblem(
                ApiResult.NO_RESPONSE, 503, "github-unavailable", "GitHub unavailable", "GitHub: " + detail);
    }

    /** The bundles of a recording: one per line. */
    private List<JsonNode> readRecorded(String source) throws IOException {
        return GitHubImport.parse(ResourceVerbs.readInput(source));
    }

    /** Lists the repository and fetches the bundle of every issue (pull requests are skipped before any extra request). */
    private List<JsonNode> fetch() throws IOException, InterruptedException {
        String token = token(System.getenv());
        if (token == null) {
            spec.commandLine()
                    .getErr()
                    .println("taskplan: no GitHub token (set " + TOKEN_ENV
                            + " or log in with gh); the rate limit is low");
        }
        GitHubClient client = GitHubClient.http(apiUrl, token);
        List<JsonNode> bundles = new ArrayList<>();
        for (JsonNode issue : client.list(GitHubClient.issuesUrl(apiUrl, repo))) {
            if (issue.has("pull_request")) {
                continue;
            }
            bundles.add(client.bundle(apiUrl, repo, issue));
        }
        return bundles;
    }

    /** The token from the environment, else from {@code gh auth token}; null when neither gives one. */
    static String token(Map<String, String> env) {
        String fromEnv = env.get(TOKEN_ENV);
        if (fromEnv != null && !fromEnv.isBlank()) {
            return fromEnv.strip();
        }
        try {
            Process gh = new ProcessBuilder("gh", "auth", "token")
                    .redirectError(ProcessBuilder.Redirect.DISCARD)
                    .start();
            String out = new String(gh.getInputStream().readAllBytes(), StandardCharsets.UTF_8).strip();
            if (!gh.waitFor(10, TimeUnit.SECONDS) || gh.exitValue() != 0 || out.isEmpty()) {
                return null;
            }
            return out;
        } catch (IOException e) {
            return null;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        }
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
