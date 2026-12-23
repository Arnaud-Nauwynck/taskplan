package org.taskplan.cli.e2e;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.InputStream;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.io.TempDir;
import org.taskplan.cli.cmd.LocalServer;
import org.taskplan.client.Json;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * End-to-end golden tests of the {@code taskplan} CLI against a real server (PRD-technical.md, Testing).
 *
 * <p>A server jar (file backend, bootstrap token) runs in a temporary data directory; the CLI runs as a process (the native
 * executable when {@value #CLI_BINARY_PROPERTY} names one, else the portable jar). The scenario is a DAG of five tasks: create,
 * next, claim, a conflicting claim (exit 3), close without outputs (exit 5), close with outputs (newly unblocked tasks), context,
 * show, unknown id (exit 4), bad token (exit 6) and server down (exit 7). Each step's stdout is normalized (ids, times and
 * versions are volatile) and compared to {@code src/test/testdata/golden/<step>.golden.json}. Run with
 * {@code -Dgolden.update=true} to regenerate the goldens.
 *
 * <p>Runs only with {@code -Dtaskplan.e2e=true} (see the {@code e2e} profile and {@code make test-e2e}).
 */
@EnabledIfSystemProperty(named = "taskplan.e2e", matches = "true")
class CliGoldenIT {

    /** Native executable of the CLI; when unset, the portable jar is used. */
    static final String CLI_BINARY_PROPERTY = "taskplan.cli.binary";

    /** Portable CLI jar, used when no native executable is given. */
    static final String CLI_JAR_PROPERTY = "taskplan.cli.jar";

    /** Server jar started for the scenario. */
    static final String SERVER_JAR_PROPERTY = "taskplan.server.jar";

    /** Set to true to rewrite the goldens instead of comparing. */
    static final String UPDATE_PROPERTY = "golden.update";

    static final String PLAN = "golden";
    static final String BOB = "bob";

    /** The bootstrap admin token of the started server; generated per run. */
    static String adminToken;

    static final Path GOLDEN_DIR = Path.of("src", "test", "testdata", "golden");

    /** How long a {@code next} step waits for the ready operator to publish the expected tasks. */
    static final Duration READY_TIMEOUT = Duration.ofSeconds(30);

    static final Duration READY_POLL = Duration.ofMillis(200);

    private static final Pattern DAY_ID = Pattern.compile("\\d{4}-\\d{2}-\\d{2}:\\d+");
    private static final Pattern INSTANT =
            Pattern.compile("\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}(\\.\\d+)?(Z|[+-]\\d{2}:\\d{2})?");
    private static final Pattern VERSION = Pattern.compile("(\"(?:version|resourceVersion)\"\\s*:\\s*)\\d+");

    @TempDir
    static Path tempDir;

    private static Process server;
    private static String serverUrl;
    private static String bobToken;
    private static final HttpClient HTTP =
            HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

    /**
     * One CLI invocation. {@code save} names a placeholder ({@code {NAME}}) to set from the stdout's {@code id}. A non-empty
     * {@code awaitReady} makes the step poll until {@code next} lists exactly those saved tasks: readiness is computed by
     * the server's ready operator, asynchronously after a close or create.
     */
    record Step(String name, String principal, String save, int expectExit, List<String> awaitReady, String... args) {}

    /** The steps, in order; {@code {NAME}} in args is replaced by an id saved by an earlier step. */
    static final List<Step> STEPS = List.of(
            // Tasks are created unstarted: the ready operator only labels open tasks (backlog, unstarted, started) as
            // ready.
            new Step(
                    "create-design",
                    "admin",
                    "A",
                    0,
                    List.of(),
                    "create",
                    "--title",
                    "Design the API",
                    "--kind",
                    "task",
                    "--priority",
                    "1",
                    "--status",
                    "unstarted"),
            new Step(
                    "create-server",
                    "admin",
                    "B",
                    0,
                    List.of(),
                    "create",
                    "--title",
                    "Implement the server",
                    "--blocked-by",
                    "{A}",
                    "--status",
                    "unstarted"),
            new Step(
                    "create-cli",
                    "admin",
                    "C",
                    0,
                    List.of(),
                    "create",
                    "--title",
                    "Implement the CLI",
                    "--blocked-by",
                    "{A}",
                    "--status",
                    "unstarted"),
            new Step(
                    "create-integration",
                    "admin",
                    "D",
                    0,
                    List.of(),
                    "create",
                    "--title",
                    "Integration tests",
                    "--blocked-by",
                    "{B}",
                    "--blocked-by",
                    "{C}",
                    "--status",
                    "unstarted"),
            new Step(
                    "create-release",
                    "admin",
                    "E",
                    0,
                    List.of(),
                    "create",
                    "--title",
                    "Release notes",
                    "--blocked-by",
                    "{D}",
                    "--status",
                    "unstarted"),
            new Step("next-initial", "admin", null, 0, List.of("A"), "next"),
            new Step("claim", "admin", null, 0, List.of(), "claim", "{A}"),
            new Step("claim-conflict", "bob", null, 3, List.of(), "claim", "{A}"),
            new Step(
                    "close-without-outputs",
                    "admin",
                    null,
                    5,
                    List.of(),
                    "close",
                    "{A}",
                    "--reason",
                    "done",
                    "--summary",
                    "Design written"),
            new Step(
                    "close-with-outputs",
                    "admin",
                    null,
                    0,
                    List.of(),
                    "close",
                    "{A}",
                    "--reason",
                    "done",
                    "--summary",
                    "API design written",
                    "--files",
                    "docs/design.md"),
            new Step("next-after-close", "admin", null, 0, List.of("B", "C"), "next"),
            new Step("claim-b", "admin", null, 0, List.of(), "claim", "{B}"),
            new Step("context", "admin", null, 0, List.of(), "context", "{B}"),
            new Step("show-with-deps", "admin", null, 0, List.of(), "show", "{D}", "--with", "deps"),
            new Step("show-unknown-id", "admin", null, 4, List.of(), "show", "2099-01-01:999"),
            new Step("bad-token", "bad", null, 6, List.of(), "show", "{A}"),
            new Step("server-down", "down", null, 7, List.of(), "show", "{A}"));

    @BeforeAll
    static void startServer() throws IOException, InterruptedException {
        Path jar = Path.of(System.getProperty(SERVER_JAR_PROPERTY, "../server/target/taskplan-server.jar"))
                .toAbsolutePath();
        assertThat(jar).as("server jar (-D%s)", SERVER_JAR_PROPERTY).isRegularFile();
        int port = freePort();
        serverUrl = LocalServer.url(port);
        Path dataDir = tempDir.resolve("data");
        adminToken = LocalServer.newToken(new SecureRandom());
        Process started = LocalServer.launch(
                LocalServer.serverCommand(LocalServer.javaExecutable(System.getenv()), jar, port, dataDir),
                LocalServer.logFile(dataDir),
                Map.of(LocalServer.TOKEN_ENV, adminToken));
        server = started;
        LocalServer.awaitHealthy(HTTP, serverUrl, started, LocalServer.logFile(dataDir), Duration.ofSeconds(120));
        setUpBob();
    }

    @AfterAll
    static void stopServer() throws IOException, InterruptedException {
        if (server != null) {
            server.destroy();
            server.waitFor(30, TimeUnit.SECONDS);
            // The data directory is deleted with the test; keep the server log for diagnosis.
            Path log = LocalServer.logFile(tempDir.resolve("data"));
            if (Files.isRegularFile(log)) {
                Files.createDirectories(Path.of("target"));
                Files.copy(log, Path.of("target", "e2e-server.log"), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            }
        }
    }

    @Test
    void scenarioMatchesGoldens() throws IOException, InterruptedException {
        boolean update = Boolean.getBoolean(UPDATE_PROPERTY);
        Map<String, String> ids = new LinkedHashMap<>();
        Ids placeholders = new Ids();
        List<String> failures = new ArrayList<>();

        for (Step step : STEPS) {
            List<String> args = new ArrayList<>();
            for (String arg : step.args()) {
                args.add(fill(arg, ids));
            }
            Cli.Result result = runCli(step.principal(), args);
            if (!step.awaitReady().isEmpty()) {
                result = awaitReady(step, args, ids, result);
                List<String> expected =
                        step.awaitReady().stream().map(ids::get).sorted().toList();
                if (!listedIds(result).stream().sorted().toList().equals(expected)) {
                    // Not a golden to record: the ready tasks never appeared (see target/e2e-server.log).
                    failures.add(step.name() + ": expected ready tasks " + expected + " but next listed "
                            + listedIds(result) + " (exit " + result.exit() + ")");
                    continue;
                }
            }

            assertThat(result.exit())
                    .as("exit code of %s; stderr: %s", step.name(), result.stderr())
                    .isEqualTo(step.expectExit());
            if (step.save() != null) {
                ids.put(
                        step.save(),
                        Json.mapper().readTree(result.stdout()).path("id").asString());
            }

            String normalized = normalize(result.stdout(), placeholders);
            String golden = document(step.name(), result.exit(), normalized);
            Path file = GOLDEN_DIR.resolve(step.name() + ".golden.json");
            if (update) {
                Files.createDirectories(GOLDEN_DIR);
                Files.writeString(file, golden + "\n", StandardCharsets.UTF_8);
            } else if (!Files.isRegularFile(file)) {
                failures.add(step.name() + ": missing golden " + file + "; actual:\n" + golden);
            } else {
                String expected = Files.readString(file, StandardCharsets.UTF_8).strip();
                if (!expected.equals(golden.strip())) {
                    failures.add(step.name() + ": output differs from " + file + "; actual:\n" + golden);
                }
            }
        }
        assertThat(failures)
                .as("golden mismatches (rerun with -D%s=true to update)", UPDATE_PROPERTY)
                .isEmpty();
    }

    /**
     * Repeats the {@code next} call of {@code step} until it lists exactly the tasks named in {@code awaitReady}, in any
     * order, or the timeout passes; returns the last result. The answer returned is the one that matched (its order is
     * what the golden records).
     */
    private static Cli.Result awaitReady(Step step, List<String> args, Map<String, String> ids, Cli.Result first)
            throws IOException, InterruptedException {
        List<String> expected =
                step.awaitReady().stream().map(ids::get).sorted().toList();
        Cli.Result result = first;
        long deadline = System.nanoTime() + READY_TIMEOUT.toNanos();
        while (result.exit() != 0
                || !listedIds(result).stream().sorted().toList().equals(expected)) {
            if (System.nanoTime() > deadline) {
                return result;
            }
            Thread.sleep(READY_POLL.toMillis());
            result = runCli(step.principal(), args);
        }
        return result;
    }

    /** The ids in the {@code items} of a list body; empty when the body has none. */
    static List<String> listedIds(Cli.Result result) throws IOException {
        List<String> listed = new ArrayList<>();
        Json.mapper()
                .readTree(result.stdout())
                .path("items")
                .forEach(item -> listed.add(item.path("id").asString()));
        return listed;
    }

    /** Runs one CLI call; {@code principal} selects the token: admin, bob, bad (an unknown token) or down (no server). */
    private static Cli.Result runCli(String principal, List<String> args) throws IOException, InterruptedException {
        String url = "down".equals(principal) ? unusedUrl() : serverUrl;
        String token = switch (principal) {
            case "admin" -> adminToken;
            case "bob" -> bobToken;
            default -> "tp_not-a-real-token";
        };
        List<String> full = new ArrayList<>(List.of(
                "--server", url, "--token", token, "--plan", PLAN, "--agent", principal.equals("bob") ? BOB : "alice"));
        full.addAll(args);
        return Cli.run(full, tempDir);
    }

    /**
     * Creates the plan {@value #PLAN}, the service account {@value #BOB} with an API key and an agent role binding: a second
     * principal, so that a claim by it conflicts with the admin's claim.
     */
    private static void setUpBob() throws IOException, InterruptedException {
        // Types with a client-provided id take the id in the body of a POST to the collection.
        post("/plans", "{\"id\":\"" + PLAN + "\"}");
        post("/plans/root/service-account", "{\"id\":\"" + BOB + "\"}");
        JsonNode key = Json.mapper()
                .readTree(
                        post("/plans/root/api-key", "{\"id\":\"" + BOB + "-key\",\"serviceAccount\":\"" + BOB + "\"}"));
        bobToken = key.path("secret").asString();
        assertThat(bobToken).startsWith("tp_");
        post(
                "/plans/root/role-binding",
                "{\"id\":\"" + BOB + "-agent\",\"subjects\":[{\"kind\":\"service-account\",\"name\":\"" + BOB
                        + "\"}],\"roleRef\":\"agent\"}");
    }

    /** POST with the admin token on the {@code /api/v1} API; returns the response body of a 2xx answer. */
    private static String post(String path, String json) throws IOException, InterruptedException {
        HttpRequest request = HttpRequest.newBuilder(URI.create(serverUrl + "/api/v1" + path))
                .header("Authorization", "Bearer " + adminToken)
                .header("Content-Type", "application/json")
                .timeout(Duration.ofSeconds(30))
                .POST(HttpRequest.BodyPublishers.ofString(json))
                .build();
        HttpResponse<String> response = HTTP.send(request, HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode())
                .as("POST %s: %s", path, response.body())
                .isBetween(200, 299);
        return response.body();
    }

    /** Replaces {@code {NAME}} with the saved id. */
    static String fill(String arg, Map<String, String> ids) {
        String out = arg;
        for (Map.Entry<String, String> e : ids.entrySet()) {
            out = out.replace("{" + e.getKey() + "}", e.getValue());
        }
        return out;
    }

    /**
     * Normalizes a stdout body for comparison: day ids become {@code <id-N>} (numbered by first appearance), instants become
     * {@code <time>} and versions {@code "<version>"}. A JSON body is re-indented; any other body is kept as text.
     */
    static String normalize(String stdout, Ids ids) {
        String text = stdout == null ? "" : stdout;
        if (text.isBlank()) {
            return "";
        }
        // Ids in URLs are percent-encoded (2026-12-22%3A1): decode the colon so one pattern covers both forms.
        text = text.replace("%3A", ":");
        text = VERSION.matcher(text).replaceAll("$1\"<version>\"");
        text = replaceAll(text, INSTANT, "<time>");
        text = replaceAllMapped(text, DAY_ID, ids::placeholderFor);
        try {
            JsonNode tree = Json.mapper().readTree(text);
            dropOperatorTiming(tree);
            return Json.write(tree, true);
        } catch (RuntimeException e) {
            return text;
        }
    }

    /**
     * The ready operator writes {@code labels.ready} (and so {@code updatedBy}) asynchronously: whether a response already
     * shows that write depends on timing. Removes the label and masks the principal, at any depth. Readiness itself is
     * checked by the {@code awaitReady} steps.
     */
    private static void dropOperatorTiming(JsonNode node) {
        if (node instanceof ObjectNode object) {
            if (object.has("updatedBy")) {
                object.put("updatedBy", "<principal>");
            }
            if (object.get("labels") instanceof ObjectNode labels) {
                labels.remove("ready");
                if (labels.isEmpty()) {
                    object.remove("labels");
                }
            }
        }
        node.forEach(CliGoldenIT::dropOperatorTiming);
    }

    /** The golden document for one step: its exit code and normalized stdout (as JSON when it is JSON). */
    static String document(String name, int exit, String normalizedStdout) {
        ObjectNode root = Json.mapper().createObjectNode();
        root.put("step", name);
        root.put("exit", exit);
        JsonNode body = null;
        if (!normalizedStdout.isBlank()) {
            try {
                body = Json.mapper().readTree(normalizedStdout);
            } catch (RuntimeException e) {
                body = null;
            }
        }
        if (body != null) {
            root.set("stdout", body);
        } else {
            root.put("stdout", normalizedStdout);
        }
        return Json.write(root, true);
    }

    private static String replaceAll(String text, Pattern pattern, String replacement) {
        return pattern.matcher(text).replaceAll(Matcher.quoteReplacement(replacement));
    }

    private static String replaceAllMapped(
            String text, Pattern pattern, java.util.function.Function<String, String> f) {
        Matcher m = pattern.matcher(text);
        StringBuilder sb = new StringBuilder();
        while (m.find()) {
            m.appendReplacement(sb, Matcher.quoteReplacement(f.apply(m.group())));
        }
        m.appendTail(sb);
        return sb.toString();
    }

    /** Assigns {@code <id-N>} placeholders to ids in order of first appearance. */
    static final class Ids {
        private final Map<String, String> byId = new LinkedHashMap<>();

        String placeholderFor(String id) {
            return byId.computeIfAbsent(id, k -> "<id-" + (byId.size() + 1) + ">");
        }
    }

    private static int freePort() throws IOException {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }

    /** A URL with nothing listening on it: the port of a socket that was just closed. */
    private static String unusedUrl() throws IOException {
        return LocalServer.url(freePort());
    }

    /** Runs the taskplan CLI as a child process, with no configuration from the user's environment. */
    static final class Cli {

        private Cli() {}

        record Result(int exit, String stdout, String stderr) {}

        /** The CLI invocation with {@code args}, not started yet. */
        static ProcessBuilder builder(List<String> args, Path home) {
            List<String> command = new ArrayList<>();
            String binary = System.getProperty(CLI_BINARY_PROPERTY);
            if (binary != null && !binary.isBlank()) {
                command.add(Path.of(binary).toAbsolutePath().toString());
            } else {
                Path jar = Path.of(System.getProperty(CLI_JAR_PROPERTY, "target/taskplan.jar"))
                        .toAbsolutePath();
                assertThat(jar).as("cli jar (-D%s)", CLI_JAR_PROPERTY).isRegularFile();
                command.add(LocalServer.javaExecutable(System.getenv()));
                command.add("-jar");
                command.add(jar.toString());
            }
            command.addAll(args);
            ProcessBuilder builder = new ProcessBuilder(command);
            Map<String, String> env = builder.environment();
            env.keySet().removeIf(k -> k.startsWith("TASKPLAN_"));
            env.put("HOME", home.toString());
            env.put("XDG_CONFIG_HOME", home.resolve("config").toString());
            env.put("XDG_DATA_HOME", home.resolve("data-cli").toString());
            return builder;
        }

        static Result run(List<String> args, Path home) throws IOException, InterruptedException {
            ProcessBuilder builder = builder(args, home);
            Process process = builder.start();
            String stdout;
            String stderr;
            try (InputStream out = process.getInputStream();
                    InputStream err = process.getErrorStream()) {
                stdout = new String(out.readAllBytes(), StandardCharsets.UTF_8);
                stderr = new String(err.readAllBytes(), StandardCharsets.UTF_8);
            }
            if (!process.waitFor(120, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                throw new IllegalStateException("taskplan did not exit: " + builder.command());
            }
            return new Result(process.exitValue(), stdout, stderr);
        }
    }
}
