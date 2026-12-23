package org.taskplan.cli.e2e;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.stream.IntStream;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.io.TempDir;
import org.taskplan.cli.cmd.LocalServer;
import org.taskplan.cli.runner.RunTokens;
import org.taskplan.cli.runner.WorkspaceUsage;
import org.taskplan.cli.runner.WorkspaceUsage.Access;
import org.taskplan.cli.runner.WorkspaceUsage.Admission;
import org.taskplan.client.Json;
import org.taskplan.client.api.ApiClient.ListOptions;
import org.taskplan.client.api.ApiException;
import org.taskplan.client.http.HttpApiClient;
import org.taskplan.client.model.Resource;
import tools.jackson.databind.node.ObjectNode;

/**
 * End-to-end test of {@code taskplan runner} against a real server: registration of the slot workspaces, lease heartbeats,
 * the informer on bound tasks, lease expiry after a kill and drain on SIGTERM. The runner is a child process running the
 * portable jar (or the native executable) with the API key of a service account bound to the built-in {@code runner} role.
 *
 * <p>Runs only with {@code -Dtaskplan.e2e=true} (see the {@code e2e} profile and {@code make test-e2e}).
 */
@EnabledIfSystemProperty(named = "taskplan.e2e", matches = "true")
class RunnerIT {

    private static final String PLAN = "runner-it";
    private static final String POOL = "pool-a";
    private static final String HOST = "it-host";
    private static final Duration TTL = Duration.ofSeconds(6);
    private static final Duration TIMEOUT = Duration.ofSeconds(60);
    private static final List<String> WORKSPACES =
            List.of(HOST + "/" + POOL + "/slot-1", HOST + "/" + POOL + "/slot-2");

    @TempDir
    static Path tempDir;

    private static Process server;
    private static String serverUrl;
    private static HttpApiClient admin;
    private static String runnerToken;

    private Process runner;

    @BeforeAll
    static void startServer() throws IOException, InterruptedException {
        Path jar = Path.of(System.getProperty(CliGoldenIT.SERVER_JAR_PROPERTY, "../server/target/taskplan-server.jar"))
                .toAbsolutePath();
        assertThat(jar).as("server jar").isRegularFile();
        int port;
        try (ServerSocket socket = new ServerSocket(0)) {
            port = socket.getLocalPort();
        }
        serverUrl = LocalServer.url(port);
        Path dataDir = tempDir.resolve("data");
        String adminToken = LocalServer.newToken(new SecureRandom());
        server = LocalServer.launch(
                LocalServer.serverCommand(LocalServer.javaExecutable(System.getenv()), jar, port, dataDir),
                LocalServer.logFile(dataDir),
                // All tests share one runner principal: the admission burst must not depend on what ran before it.
                Map.of(LocalServer.TOKEN_ENV, adminToken, "TASKPLAN_RATELIMIT_ENABLED", "false"));
        try (HttpClient http = HttpClient.newHttpClient()) {
            LocalServer.awaitHealthy(http, serverUrl, server, LocalServer.logFile(dataDir), Duration.ofSeconds(120));
        }
        admin = HttpApiClient.builder(serverUrl).token(adminToken).build();
        createPlan(adminToken);
        create("root", "service-account", "{\"id\":\"runner-1\"}");
        Resource key = create("root", "api-key", "{\"id\":\"runner-1-key\",\"serviceAccount\":\"runner-1\"}");
        runnerToken = String.valueOf(key.additionalProperties().get("secret"));
        create(
                "root",
                "role-binding",
                "{\"id\":\"runner-1\",\"subjects\":[{\"kind\":\"service-account\",\"name\":\"runner-1\"}],"
                        + "\"roleRef\":\"runner\"}");
        buildFixture();
        createPool(POOL, "");
    }

    /** The repositories of the git spike, small. */
    private static void buildFixture() throws IOException, InterruptedException {
        ProcessBuilder builder = new ProcessBuilder(
                        "bash",
                        "src/test/gitspike/fixture.sh",
                        tempDir.resolve("remote").toString())
                .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                .redirectError(ProcessBuilder.Redirect.INHERIT);
        builder.environment().put("FILES", "3");
        builder.environment().put("COMMITS", "2");
        assertThat(builder.start().waitFor()).isZero();
    }

    private static void createPool(String pool, String templateFields) {
        create(
                PLAN,
                "workspace-pool",
                "{\"id\":\"" + pool + "\",\"min\":0,\"max\":2,\"template\":{\"repository\":\""
                        + tempDir.resolve("remote/mono.git").toUri() + "\",\"baseRef\":\"main\"" + templateFields
                        + "}}");
    }

    @AfterAll
    static void stopServer() throws IOException, InterruptedException {
        if (admin != null) {
            admin.close();
        }
        if (server != null) {
            server.destroy();
            server.waitFor(30, TimeUnit.SECONDS);
            Path log = LocalServer.logFile(tempDir.resolve("data"));
            if (Files.isRegularFile(log)) {
                Files.createDirectories(Path.of("target"));
                Files.copy(log, Path.of("target", "e2e-runner-server.log"), StandardCopyOption.REPLACE_EXISTING);
            }
        }
    }

    @AfterEach
    void killRunner() {
        if (runner != null) {
            runner.destroyForcibly();
        }
    }

    @Test
    void registersHeartbeatsExpiresWhenKilledAndDrainsOnShutdown() throws Exception {
        Path firstLog = tempDir.resolve("runner-1.log");
        runner = startRunner(firstLog);
        await("start", firstLog, () -> read(firstLog).contains("\"runner.started\""));
        for (String workspace : WORKSPACES) {
            assertThat(field("lease", workspace, "holder")).isEqualTo("service-account:runner-1");
            assertThat(field("workspace", workspace, "host")).isEqualTo(HOST);
        }
        awaitIdle(firstLog, WORKSPACES);

        // Heartbeats keep the leases alive well past their TTL.
        Instant firstBeat = Instant.parse(field("workspace", WORKSPACES.get(0), "lastHeartbeatTime"));
        Thread.sleep(TTL.multipliedBy(2).toMillis());
        for (String workspace : WORKSPACES) {
            assertThat(find("lease", workspace)).as("lease of %s", workspace).isNotNull();
        }
        assertThat(Instant.parse(field("workspace", WORKSPACES.get(0), "lastHeartbeatTime")))
                .isAfter(firstBeat.plus(TTL));

        // The informer sees a task bound to one of the runner's workspaces.
        Resource task = create(PLAN, "task", "{\"title\":\"bound\",\"spec\":\"run me\"}");
        ObjectNode binding = Json.mapper().createObjectNode().put("workspace", WORKSPACES.get(1));
        admin.patch(PLAN, "task", task.id(), binding, null);
        await("task.bound", firstLog, () -> read(firstLog).contains("\"task.bound\""));

        // A killed runner releases nothing: its leases expire.
        runner.destroyForcibly();
        assertThat(runner.waitFor(30, TimeUnit.SECONDS)).isTrue();
        await("lease expiry", firstLog, () -> WORKSPACES.stream().allMatch(w -> find("lease", w) == null));
        for (String workspace : WORKSPACES) {
            assertThat(field("workspace", workspace, "phase")).isNotEqualTo("draining");
        }

        // A restarted runner adopts its workspaces; SIGTERM drains them and releases the leases.
        Path secondLog = tempDir.resolve("runner-2.log");
        runner = startRunner(secondLog);
        await("start after restart", secondLog, () -> read(secondLog).contains("\"runner.started\""));
        assertThat(read(secondLog)).contains("\"workspace.adopted\"");
        awaitIdle(secondLog, WORKSPACES);
        runner.destroy();
        assertThat(runner.waitFor(30, TimeUnit.SECONDS)).isTrue();
        assertThat(read(secondLog)).contains("\"runner.stopped\"");
        for (String workspace : WORKSPACES) {
            assertThat(field("workspace", workspace, "phase")).isEqualTo("draining");
            assertThat(find("lease", workspace)).as("lease of %s", workspace).isNull();
        }
        assertThat(tempDir.resolve("runner.stdout")).isEmptyFile();
    }

    @Test
    void provisionsFailsOnASetupCommandAndReprovisionsOnAConfigurationChange() throws Exception {
        String pool = "pool-p";
        String workspace = HOST + "/" + pool + "/slot-1";
        createPool(pool, ",\"sparsePaths\":[\"services/api\"]");
        Path log = tempDir.resolve("runner-p.log");
        Path root = tempDir.resolve("root-p");
        Path slot = root.resolve("slots/1");

        runner = startRunner(log, pool, 1, root);
        await("provisioning to idle", log, () -> read(log).contains("\"workspace.provisioned\""));
        awaitIdle(log, List.of(workspace));
        assertThat(field("workspace", workspace, "path")).isEqualTo(slot.toString());
        assertThat(slot.resolve("services/api/src")).isDirectory();
        assertThat(slot.resolve("services/web")).doesNotExist();

        patchTemplate(pool, "{\"sparsePaths\":[\"services/web\"],\"setupCommands\":[\"echo no-deps; exit 3\"]}");
        await("broken", log, () -> "broken".equals(field("workspace", workspace, "phase")));
        assertThat(field("workspace", workspace, "message"))
                .contains("setup command 1")
                .contains("exit code 3")
                .contains("no-deps");

        patchTemplate(pool, "{\"setupCommands\":[\"touch ready\"]}");
        awaitIdle(log, List.of(workspace));
        assertThat(slot.resolve("ready")).exists();
        assertThat(slot.resolve("services/web/src")).isDirectory();
        assertThat(slot.resolve("services/api")).doesNotExist();
        assertThat(field("workspace", workspace, "message")).isEqualTo("null");

        runner.destroy();
        assertThat(runner.waitFor(30, TimeUnit.SECONDS)).isTrue();
    }

    private static void patchTemplate(String pool, String fields) {
        ObjectNode patch = Json.mapper().createObjectNode();
        patch.set("template", Json.mapper().readTree(fields));
        admin.patch(PLAN, "workspace-pool", pool, patch, null);
    }

    private static void awaitIdle(Path log, List<String> workspaces) throws InterruptedException {
        await("idle", log, () -> workspaces.stream().allMatch(w -> "idle".equals(field("workspace", w, "phase"))));
    }

    /** Admissions against the real optimistic concurrency and the workspace-usage hook, under the runner role. */
    @Test
    void runTokenOnlyReadsTheTasksOfItsPlan() {
        try (HttpApiClient client =
                HttpApiClient.builder(serverUrl).token(runnerToken).build()) {
            String token = new RunTokens(client, runnerToken).forRun(PLAN, Duration.ofMinutes(5));

            assertThat(token).isNotEqualTo(runnerToken);
            try (HttpApiClient executor =
                    HttpApiClient.builder(serverUrl).token(token).build()) {
                executor.list(ListOptions.of(PLAN, "task"));
                assertThatThrownBy(() -> executor.list(ListOptions.of(PLAN, "workspace")))
                        .isInstanceOfSatisfying(
                                ApiException.class, e -> assertThat(e.status()).isEqualTo(403));
            }
        }
    }

    @Test
    void concurrentAdmissionsFollowTheReaderWriterLock() throws Exception {
        String workspace = "usage-it/slot-1";
        ObjectNode body = Json.mapper()
                .createObjectNode()
                .put("id", workspace)
                .put("host", "usage-it")
                .put("path", "/tmp/usage-it")
                .put("repository", "https://example.org/repo.git")
                .put("baseRef", "main")
                .put("phase", "idle")
                .put("lastHeartbeatTime", "2026-12-22T10:00:00Z");
        body.putArray("executors").add("shell");
        admin.create(PLAN, "workspace", body);
        try (HttpApiClient client =
                HttpApiClient.builder(serverUrl).token(runnerToken).build()) {
            WorkspaceUsage usage = new WorkspaceUsage(client, PLAN);

            List<String> writers = admitted(usage, workspace, Access.READ_WRITE, 1);
            assertThat(writers).hasSize(1);
            assertThat(field("workspace", workspace, "phase")).isEqualTo("busy");
            assertThat(usage.tryAdmit(workspace, "2026-12-22:50", Access.READ_ONLY))
                    .isEqualTo(Admission.WAIT);

            usage.release(workspace, writers.get(0));
            assertThat(field("workspace", workspace, "phase")).isEqualTo("cleaning");
            ObjectNode cleaned = Json.mapper().createObjectNode().put("phase", "idle");
            admin.patch(PLAN, "workspace", workspace, cleaned, null);

            List<String> readers = admitted(usage, workspace, Access.READ_ONLY, 101);
            assertThat(readers).hasSize(10);
            assertThat(usage.tryAdmit(workspace, "2026-12-22:51", Access.READ_WRITE))
                    .isEqualTo(Admission.WAIT);
            readers.forEach(run -> usage.release(workspace, run));
            assertThat(usage.tryAdmit(workspace, "2026-12-22:51", Access.READ_WRITE))
                    .isEqualTo(Admission.ADMITTED);
        }
    }

    /** Ten virtual threads ask at once; returns the runs that were admitted. */
    private static List<String> admitted(WorkspaceUsage usage, String workspace, Access access, int firstRun)
            throws Exception {
        CountDownLatch go = new CountDownLatch(1);
        List<String> admitted = new ArrayList<>();
        try (ExecutorService threads = Executors.newVirtualThreadPerTaskExecutor()) {
            List<String> runs = IntStream.range(firstRun, firstRun + 10)
                    .mapToObj(n -> "2026-12-22:" + n)
                    .toList();
            List<Future<Admission>> results = runs.stream()
                    .map(run -> threads.submit(() -> {
                        go.await();
                        return usage.tryAdmit(workspace, run, access);
                    }))
                    .toList();
            go.countDown();
            for (int i = 0; i < runs.size(); i++) {
                if (results.get(i).get() == Admission.ADMITTED) {
                    admitted.add(runs.get(i));
                }
            }
        }
        return admitted;
    }

    private static Process startRunner(Path stderr) throws IOException {
        return startRunner(stderr, POOL, 2, tempDir.resolve("root"));
    }

    private static Process startRunner(Path stderr, String pool, int slots, Path root) throws IOException {
        List<String> command = new ArrayList<>();
        String binary = System.getProperty(CliGoldenIT.CLI_BINARY_PROPERTY);
        if (binary != null && !binary.isBlank()) {
            command.add(Path.of(binary).toAbsolutePath().toString());
        } else {
            command.add(LocalServer.javaExecutable(System.getenv()));
            command.add("-jar");
            command.add(Path.of(System.getProperty(CliGoldenIT.CLI_JAR_PROPERTY, "target/taskplan.jar"))
                    .toAbsolutePath()
                    .toString());
        }
        command.addAll(List.of("--server", serverUrl, "--token", runnerToken, "--plan", PLAN));
        command.addAll(List.of("runner", "--pool", pool, "--slots", Integer.toString(slots), "--host", HOST));
        command.addAll(List.of("--root", root.toString(), "--ttl", TTL.toSeconds() + "s"));
        ProcessBuilder builder = new ProcessBuilder(command)
                .redirectOutput(tempDir.resolve("runner.stdout").toFile())
                .redirectError(stderr.toFile());
        builder.environment().keySet().removeIf(k -> k.startsWith("TASKPLAN_"));
        builder.environment().put("HOME", tempDir.toString());
        builder.environment().put("XDG_CONFIG_HOME", tempDir.resolve("config").toString());
        return builder.start();
    }

    /** Plans have their own endpoint, which the resource client does not cover. */
    private static void createPlan(String adminToken) throws IOException, InterruptedException {
        HttpRequest request = HttpRequest.newBuilder(URI.create(serverUrl + "/api/v1/plans"))
                .header("Authorization", "Bearer " + adminToken)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("{\"id\":\"" + PLAN + "\"}"))
                .build();
        try (HttpClient http = HttpClient.newHttpClient()) {
            assertThat(http.send(request, HttpResponse.BodyHandlers.discarding())
                            .statusCode())
                    .isEqualTo(201);
        }
    }

    private static Resource create(String plan, String type, String json) {
        return admin.create(plan, type, (ObjectNode) Json.mapper().readTree(json));
    }

    private static Resource find(String type, String id) {
        try {
            return admin.get(PLAN, type, id);
        } catch (ApiException e) {
            if (e.status() == 404) {
                return null;
            }
            throw e;
        }
    }

    private static String field(String type, String id, String name) {
        return String.valueOf(admin.get(PLAN, type, id).additionalProperties().get(name));
    }

    private static String read(Path file) {
        try {
            return Files.readString(file);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static void await(String what, Path runnerLog, BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + TIMEOUT.toNanos();
        while (!condition.getAsBoolean()) {
            assertThat(System.nanoTime())
                    .as("timed out waiting for %s; runner log:%n%s", what, read(runnerLog))
                    .isLessThan(deadline);
            Thread.sleep(200);
        }
    }
}
