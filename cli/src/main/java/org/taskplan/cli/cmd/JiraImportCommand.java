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
import org.taskplan.cli.importer.JiraImport;
import org.taskplan.cli.tracker.JiraClient;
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
 * {@code taskplan import jira --url U --jql Q [--dry-run] [--input <file|->] [--save-bundles <file>] [...]} into {@code --plan}:
 * runs a JQL search over Jira's REST API and creates the matching issues as tasks, with their comments, parents, blockers and
 * relations (PRD.md, Migration and import, Jira column).
 *
 * <p>The credentials are {@code TASKPLAN_JIRA_USER} (an account email) with {@code TASKPLAN_JIRA_TOKEN} (an API token) for
 * basic authentication, or {@code TASKPLAN_JIRA_TOKEN} alone as a bearer token. {@code --deployment} picks Jira Cloud (REST v3,
 * the default) or Jira Data Center / Server (REST v2). {@code --input} reads bundles
 * recorded earlier, with no network; {@code --save-bundles} writes the bundles fetched in this run, so the run can be
 * replayed. A re-run creates nothing twice (the native import's idempotency); a failed request stops the run and is reported.
 */
@Command(
        name = "jira",
        description =
                "Import the Jira issues matched by a JQL search into --plan: tasks, comments, parents and blockers.")
public class JiraImportCommand implements Callable<Integer> {

    /** Environment variable holding the API token (or the bearer token). */
    static final String TOKEN_ENV = "TASKPLAN_JIRA_TOKEN";

    /** Environment variable holding the account email for basic authentication. */
    static final String USER_ENV = "TASKPLAN_JIRA_USER";

    @ParentCommand
    ImportCommand parent;

    @Spec
    CommandSpec spec;

    @Option(
            names = "--url",
            paramLabel = "<url>",
            description = "Jira site base URL, for example https://example.atlassian.net (required unless --input).")
    String url;

    @Option(
            names = "--jql",
            paramLabel = "<query>",
            description = "JQL selecting the issues to import (required unless --input).")
    String jql;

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
            names = "--deployment",
            paramLabel = "<cloud|server>",
            description = "Jira product to call: cloud (REST v3, default) or server (Data Center / Server, REST v2).")
    String deploymentName = "cloud";

    @Option(names = "--dry-run", description = "Map and validate the issues, and report them, without writing.")
    boolean dryRun;

    @Option(
            names = "--epic-link-field",
            paramLabel = "<field>",
            description = "Custom field holding the epic link of classic projects (default customfield_10014).")
    String epicLinkField = JiraImport.Fields.DEFAULT.epicLink();

    @Option(
            names = "--sprint-field",
            paramLabel = "<field>",
            description = "Custom field holding the sprints (default customfield_10020).")
    String sprintField = JiraImport.Fields.DEFAULT.sprint();

    @Option(
            names = "--story-points-field",
            paramLabel = "<field>",
            description = "Custom field holding the story points (default customfield_10016).")
    String storyPointsField = JiraImport.Fields.DEFAULT.storyPoints();

    @Override
    public Integer call() {
        ResourceVerbs.Context ctx = ResourceVerbs.Context.of(parent.root, spec);
        if (input == null && (url == null || jql == null)) {
            return ctx.emit(ResourceVerbs.invalidInput("give --url and --jql, or --input with recorded bundles"));
        }
        Credentials credentials = null;
        if (input == null) {
            credentials = credentials(System.getenv());
            if (credentials == null) {
                return ctx.emit(ResourceVerbs.invalidInput(
                        "no Jira token: set " + TOKEN_ENV + " (and " + USER_ENV + " for basic authentication)"));
            }
        }
        JiraImport.Fields fields = new JiraImport.Fields(epicLinkField, sprintField, storyPointsField);
        List<JsonNode> bundles;
        try {
            bundles = input != null ? JiraImport.parse(ResourceVerbs.readInput(input)) : fetch(credentials);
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
            converted = JiraImport.convert(bundles, fields);
        } catch (IllegalArgumentException e) {
            return ctx.emit(ResourceVerbs.invalidInput(e.getMessage()));
        }
        if (dryRun) {
            return ctx.emit(new ApiResult(200, Json.write(dryRunReport(ctx.plan(), converted), false)));
        }
        return new ImportCommand.Run(ctx, false, JiraImport.ORIGIN, converted.dropped()).execute(converted.lines());
    }

    /** A failure that reached no usable answer from Jira: a problem document with the unavailable exit code. */
    private static ApiResult unavailable(String detail) {
        return ApiResult.localProblem(
                ApiResult.NO_RESPONSE, 503, "jira-unavailable", "Jira unavailable", "Jira: " + detail);
    }

    /** Runs the search and fetches each issue's comments. */
    private List<JsonNode> fetch(Credentials credentials) throws IOException, InterruptedException {
        JiraClient client = JiraClient.http(url, deployment(deploymentName), credentials.user(), credentials.token());
        List<JsonNode> bundles = new ArrayList<>();
        for (JsonNode issue : client.search(jql)) {
            bundles.add(client.bundle(issue));
        }
        return bundles;
    }

    /** The deployment named by {@code --deployment}, matched case-insensitively; anything else is an error. */
    static JiraClient.Deployment deployment(String name) {
        for (JiraClient.Deployment deployment : JiraClient.Deployment.values()) {
            if (deployment.name().equalsIgnoreCase(name.strip())) {
                return deployment;
            }
        }
        throw new IllegalArgumentException("unknown --deployment " + name + " (use cloud or server)");
    }

    /** The credentials of the environment: the token is required, the user is optional. */
    record Credentials(String user, String token) {}

    /** The credentials from the environment, or null when there is no token. */
    static Credentials credentials(Map<String, String> env) {
        String token = env.get(TOKEN_ENV);
        if (token == null || token.isBlank()) {
            return null;
        }
        String user = env.get(USER_ENV);
        return new Credentials(user == null || user.isBlank() ? null : user.strip(), token.strip());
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
