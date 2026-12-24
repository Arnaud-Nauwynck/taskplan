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
    private static final String SUB_PLAN = PLAN + ".sub";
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
    private static String adminToken;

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
        adminToken = LocalServer.newToken(new SecureRandom());
        server = LocalServer.launch(
                LocalServer.serverCommand(LocalServer.javaExecutable(System.getenv()), jar, port, dataDir),
                LocalServer.logFile(dataDir),
                // All tests share one runner principal: the admission burst must not depend on what ran before it.
                Map.of(LocalServer.TOKEN_ENV, adminToken, "TASKPLAN_RATELIMIT_ENABLED", "false"));
        try (HttpClient http = HttpClient.newHttpClient()) {
            LocalServer.awaitHealthy(http, serverUrl, server, LocalServer.logFile(dataDir), Duration.ofSeconds(120));
        }
        admin = HttpApiClient.builder(serverUrl).token(adminToken).build();
        createPlan(adminToken, PLAN);
        createPlan(adminToken, SUB_PLAN);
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
        Resource task = create(PLAN, "task", "{\"title\":\"bound\",\"spec\":\"s\",\"shellCommand\":\"run me\"}");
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

    /**
     * A bound shell task runs in its slot: a succeeded task is completed with its output, and its workspace goes back to
     * {@code idle}; a failing command puts the task back to {@code unstarted}, unbound, with a failed taskrun.
     */
    @Test
    void runsABoundShellTaskAndReportsItsOutcome() throws Exception {
        String pool = "pool-r";
        String workspace = HOST + "/" + pool + "/slot-1";
        createPool(pool, "");
        Path log = tempDir.resolve("runner-r.log");
        runner = startRunner(log, pool, 1, tempDir.resolve("root-r"));
        await("provisioned", log, () -> read(log).contains("\"workspace.provisioned\""));
        awaitIdle(log, List.of(workspace));

        Resource done = create(
                PLAN,
                "task",
                "{\"title\":\"ok\",\"spec\":\"s\",\"shellCommand\":\"echo hello > made.txt; echo finished\"}");
        bind(done.id(), workspace);
        await("completed", log, () -> "completed".equals(field("task", done.id(), "status")));
        // The runner releases the lease and the usage after the task is written: idle comes last.
        awaitIdle(log, List.of(workspace));
        assertThat(field("task", done.id(), "closeReason")).isEqualTo("done");
        assertThat(field("task", done.id(), "outputSummary")).contains("finished");
        assertThat(field("task", done.id(), "outputFiles")).contains("made.txt");
        assertThat(find("lease", done.id())).isNull();
        assertThat(taskrunOf(done.id()).additionalProperties())
                .containsEntry("phase", "succeeded")
                .containsEntry("exitCode", 0)
                .containsEntry("executor", "shell")
                .containsEntry("workspace", workspace);

        Resource failing =
                create(PLAN, "task", "{\"title\":\"bad\",\"spec\":\"s\",\"shellCommand\":\"echo nope; exit 7\"}");
        bind(failing.id(), workspace);
        await("failed run", log, () -> "failed".equals(phaseOf(failing.id())));
        awaitIdle(log, List.of(workspace));
        assertThat(field("task", failing.id(), "status")).isEqualTo("unstarted");
        assertThat(find("task", failing.id()).additionalProperties()).doesNotContainKey("workspace");
        assertThat(find("lease", failing.id())).isNull();
        assertThat(taskrunOf(failing.id()).additionalProperties())
                .containsEntry("reason", "error")
                .containsEntry("exitCode", 7);
    }

    /**
     * A workspace of a plan serves the tasks of its sub-plans: bound ones in a push pool, ready ones in a pull pool. Their
     * taskruns and artifacts are in the task's plan, and the work of the run is kept when the slot is cleaned.
     */
    @Test
    void runsTasksOfASubPlanOnAWorkspaceOfThePlan() throws Exception {
        for (String mode : List.of("push", "pull")) {
            String pool = "pool-s-" + mode;
            String workspace = HOST + "/" + pool + "/slot-1";
            createPool(pool, "");
            admin.patch(
                    PLAN,
                    "workspace-pool",
                    pool,
                    Json.mapper().createObjectNode().put("mode", mode),
                    null);
            Path log = tempDir.resolve("runner-s-" + mode + ".log");
            runner = startRunner(log, pool, 1, tempDir.resolve("root-s-" + mode));
            await("provisioned", log, () -> read(log).contains("\"workspace.provisioned\""));
            awaitIdle(log, List.of(workspace));

            String selector = mode.equals("pull") ? ",\"workspaceSelector\":{\"pool\":\"" + pool + "\"}" : "";
            Resource task = create(
                    SUB_PLAN,
                    "task",
                    "{\"title\":\"sub\",\"spec\":\"s\",\"shellCommand\":\"echo hi > sub.txt; echo sub-ok\"" + selector
                            + "}");
            if (mode.equals("push")) {
                admin.patch(
                        SUB_PLAN,
                        "task",
                        task.id(),
                        Json.mapper().createObjectNode().put("workspace", workspace),
                        null);
            }
            await(
                    "completed",
                    log,
                    () -> "completed"
                            .equals(admin.get(SUB_PLAN, "task", task.id())
                                    .additionalProperties()
                                    .get("status")));
            await("cleaned", log, () -> read(log).contains("\"workspace.cleaned\""));
            awaitIdle(log, List.of(workspace));

            Resource done = admin.get(SUB_PLAN, "task", task.id());
            assertThat(String.valueOf(done.additionalProperties().get("outputSummary")))
                    .contains("sub-ok");
            // the diff of the run, kept at cleaning
            assertThat(String.valueOf(done.additionalProperties().get("outputRefs")))
                    .contains("artifact");
            assertThat(admin.list(ListOptions.of(SUB_PLAN, "taskrun")).items())
                    .filteredOn(
                            run -> task.id().equals(run.additionalProperties().get("task")))
                    .singleElement()
                    .satisfies(run -> {
                        assertThat(run.plan()).isEqualTo(SUB_PLAN);
                        assertThat(run.additionalProperties()).containsEntry("phase", "succeeded");
                        assertThat(run.finalizers()).isNullOrEmpty();
                    });
            runner.destroy();
            assertThat(runner.waitFor(30, TimeUnit.SECONDS)).isTrue();
        }
    }

    @Test
    void streamsALargeOutputAsChunkedArtifactsOfTheTaskrun() throws Exception {
        String pool = "pool-c";
        String workspace = HOST + "/" + pool + "/slot-1";
        createPool(pool, "");
        Path log = tempDir.resolve("runner-c.log");
        runner = startRunner(log, pool, 1, tempDir.resolve("root-c"));
        await("provisioned", log, () -> read(log).contains("\"workspace.provisioned\""));
        awaitIdle(log, List.of(workspace));

        // 5 MiB of "a\n" lines cut at 5 MiB, then "done\n": 5 MiB + 5 bytes of output.
        Resource big = create(
                PLAN,
                "task",
                "{\"title\":\"big\",\"spec\":\"s\",\"shellCommand\":\"yes a | head -c 5242880; echo done\"}");
        bind(big.id(), workspace);
        await("completed", log, () -> "completed".equals(field("task", big.id(), "status")));
        awaitIdle(log, List.of(workspace));

        Resource run = taskrunOf(big.id());
        List<Resource> chunks = admin.list(
                        new ListOptions(PLAN, "artifact", true, "taskrun=" + run.id(), null, 0, null))
                .items();
        // 5 full chunks of 1 MiB, each uploaded as a blob, then the rest inline
        assertThat(chunks).hasSize(6);
        assertThat(chunks)
                .filteredOn(c -> c.additionalProperties().containsKey("contentRef"))
                .hasSize(5)
                .allSatisfy(c -> assertThat(admin.content(PLAN, c.id())).hasSize(1 << 20));
        assertThat(chunks.stream()
                        .mapToLong(c -> ((Number) c.additionalProperties().get("size")).longValue())
                        .sum())
                .isEqualTo(5242885L);
        assertThat(chunks.stream()
                        .map(c -> ((Number) c.additionalProperties().get("chunk")).intValue())
                        .sorted()
                        .toList())
                .isEqualTo(java.util.stream.IntStream.range(0, 6).boxed().toList());
        Resource first = chunks.stream()
                .filter(c -> ((Number) c.additionalProperties().get("chunk")).intValue() == 0)
                .findFirst()
                .orElseThrow();
        assertThat(run.additionalProperties()).containsEntry("outputRef", first.id());
        assertThat(first.labels()).containsEntry("taskrun", run.id());
    }

    @Test
    void logsFollowsTheOutputWhileTheRunGoes() throws Exception {
        String pool = "pool-f";
        String workspace = HOST + "/" + pool + "/slot-1";
        createPool(pool, "");
        Path log = tempDir.resolve("runner-f.log");
        runner = startRunner(log, pool, 1, tempDir.resolve("root-f"));
        await("provisioned", log, () -> read(log).contains("\"workspace.provisioned\""));
        awaitIdle(log, List.of(workspace));

        Resource slow = create(
                PLAN,
                "task",
                "{\"title\":\"slow\",\"spec\":\"s\",\"shellCommand\":\"echo first; sleep 15; echo second\"}");
        bind(slow.id(), workspace);
        await("running", log, () -> "running".equals(phaseOf(slow.id())));
        Path out = tempDir.resolve("logs-f.out");
        Process follow = startCli(out, "logs", taskrunOf(slow.id()).id(), "-f");
        try {
            // "first" is published while the command still sleeps: the task is not completed yet.
            await(
                    "first line while running",
                    log,
                    () -> read(out).contains("first") && "started".equals(field("task", slow.id(), "status")));
            assertThat(follow.waitFor(60, TimeUnit.SECONDS)).isTrue();
            assertThat(follow.exitValue()).isZero();
            StringBuilder content = new StringBuilder();
            for (String line : read(out).strip().split("\n")) {
                content.append(Json.mapper().readTree(line).path("content").stringValue());
            }
            assertThat(content.toString()).isEqualTo("first\nsecond\n");
        } finally {
            follow.destroyForcibly();
        }
    }

    /** Runs the CLI against the test server as the runner token; stdout goes to {@code stdout}, stderr next to it. */
    private static Process startCli(Path stdout, String... args) throws IOException {
        return startCli(runnerToken, stdout, args);
    }

    private static Process startCli(String token, Path stdout, String... args) throws IOException {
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
        command.addAll(List.of("--server", serverUrl, "--token", token, "--plan", PLAN));
        command.addAll(List.of(args));
        ProcessBuilder builder = new ProcessBuilder(command)
                .redirectOutput(stdout.toFile())
                .redirectError(
                        stdout.resolveSibling(stdout.getFileName() + ".err").toFile());
        builder.environment().keySet().removeIf(k -> k.startsWith("TASKPLAN_"));
        builder.environment().put("HOME", tempDir.toString());
        builder.environment().put("XDG_CONFIG_HOME", tempDir.resolve("config").toString());
        return builder.start();
    }

    @Test
    void pullPoolRunnerClaimsItsOwnReadyTasksWithoutTheScheduler() throws Exception {
        String pool = "pool-pull";
        String workspace = HOST + "/" + pool + "/slot-1";
        createPool(pool, "");
        admin.patch(
                PLAN, "workspace-pool", pool, Json.mapper().createObjectNode().put("mode", "pull"), null);
        Path log = tempDir.resolve("runner-p.log");
        runner = startRunner(log, pool, 1, tempDir.resolve("root-p"));
        await("provisioned", log, () -> read(log).contains("\"workspace.provisioned\""));
        awaitIdle(log, List.of(workspace));

        Resource mine = create(
                PLAN,
                "task",
                "{\"title\":\"mine\",\"spec\":\"s\",\"shellCommand\":\"echo pulled > pulled.txt; echo pulled-ok\","
                        + "\"workspaceSelector\":{\"pool\":\"" + pool + "\"}}");
        Resource other = create(
                PLAN,
                "task",
                "{\"title\":\"other\",\"spec\":\"s\",\"shellCommand\":\"echo no\",\"workspaceSelector\":{\"pool\":\"elsewhere\"}}");
        await("completed", log, () -> "completed".equals(field("task", mine.id(), "status")));
        awaitIdle(log, List.of(workspace));
        assertThat(field("task", mine.id(), "closeReason")).isEqualTo("done");
        assertThat(field("task", mine.id(), "outputSummary")).contains("pulled-ok");
        assertThat(field("task", mine.id(), "outputFiles")).contains("pulled.txt");
        // Pulled work is not bound: the scheduler and the runner's bound-task informer never see it.
        assertThat(find("task", mine.id()).additionalProperties()).doesNotContainKey("workspace");
        assertThat(find("lease", mine.id())).isNull();
        assertThat(taskrunOf(mine.id()).additionalProperties())
                .containsEntry("phase", "succeeded")
                .containsEntry("workspace", workspace);
        // The task of another pool is never claimed here: it has no status and no lease.
        assertThat(find("task", other.id()).additionalProperties()).doesNotContainKey("status");
        assertThat(find("lease", other.id())).isNull();
    }

    /** A deleted taskrun or workspace stops its run; the slot is cleaned before the object disappears. */
    @Test
    void deletedTaskrunsAndWorkspacesAreCleanedBeforeTheyGo() throws Exception {
        String pool = "pool-d";
        String workspace = HOST + "/" + pool + "/slot-1";
        createPool(pool, "");
        Path log = tempDir.resolve("runner-d.log");
        Path root = tempDir.resolve("root-d");
        runner = startRunner(log, pool, 1, root);
        await("provisioned", log, () -> read(log).contains("\"workspace.provisioned\""));
        awaitIdle(log, List.of(workspace));
        assertThat(find("workspace", workspace).finalizers()).containsExactly("runner.taskplan/cleanup");

        Resource slow = create(
                PLAN, "task", "{\"title\":\"deleted\",\"spec\":\"s\",\"shellCommand\":\"touch started; sleep 120\"}");
        bind(slow.id(), workspace);
        await("running", log, () -> Files.exists(root.resolve("slots/1/started")));
        Resource run = taskrunOf(slow.id());
        assertThat(run.finalizers()).containsExactly("runner.taskplan/cleanup");

        admin.delete(PLAN, "taskrun", run.id(), null);
        await("taskrun gone", log, () -> find("taskrun", run.id()) == null);
        awaitIdle(log, List.of(workspace));
        assertThat(field("task", slow.id(), "status")).isEqualTo("unstarted");
        assertThat(root.resolve("slots/1/started")).doesNotExist();

        // The task is offered again: out of the way of the next one.
        admin.delete(PLAN, "task", slow.id(), null);
        Resource second =
                create(PLAN, "task", "{\"title\":\"busy\",\"spec\":\"s\",\"shellCommand\":\"touch again; sleep 120\"}");
        bind(second.id(), workspace);
        await("running again", log, () -> Files.exists(root.resolve("slots/1/again")));
        // A busy workspace needs --force, which the resource client does not send.
        Path out = tempDir.resolve("delete-d.out");
        Process delete = startCli(adminToken, out, "delete", "workspace", workspace, "--force");
        assertThat(delete.waitFor(60, TimeUnit.SECONDS)).isTrue();
        assertThat(delete.exitValue()).isZero();

        await("workspace gone", log, () -> find("workspace", workspace) == null);
        assertThat(root.resolve("slots/1")).doesNotExist();
        assertThat(find("lease", workspace)).isNull();
        assertThat(field("task", second.id(), "status")).isEqualTo("unstarted");
        runner.destroy();
        assertThat(runner.waitFor(30, TimeUnit.SECONDS)).isTrue();
    }

    /** A runner whose workspace lease is taken stops the run on it, and serves the slot again once the lease is free. */
    @Test
    void aLostWorkspaceLeaseCancelsTheRunAndTheSlotIsTakenAgain() throws Exception {
        String pool = "pool-l";
        String workspace = HOST + "/" + pool + "/slot-1";
        createPool(pool, "");
        Path log = tempDir.resolve("runner-l.log");
        Path root = tempDir.resolve("root-l");
        runner = startRunner(log, pool, 1, root);
        await("provisioned", log, () -> read(log).contains("\"workspace.provisioned\""));
        awaitIdle(log, List.of(workspace));
        Resource task = create(
                PLAN, "task", "{\"title\":\"lost\",\"spec\":\"s\",\"shellCommand\":\"touch started; sleep 120\"}");
        bind(task.id(), workspace);
        await("running", log, () -> Files.exists(root.resolve("slots/1/started")));

        String lease = "{\"id\":\"" + workspace + "\",\"resourceType\":\"workspace\",\"ttl\":\"PT10M\"}";
        await("lease taken", log, () -> {
            try {
                admin.delete(PLAN, "lease", workspace, null);
                create(PLAN, "lease", lease);
                return true;
            } catch (ApiException e) {
                // The runner took it again in between.
                return false;
            }
        });
        await("run stopped", log, () -> "failed".equals(phaseOf(task.id())));
        assertThat(taskrunOf(task.id()).additionalProperties()).containsEntry("reason", "stuck");
        await("requeued", log, () -> "unstarted".equals(field("task", task.id(), "status")));

        // Nothing to run when the slot comes back.
        admin.delete(PLAN, "task", task.id(), null);
        int leased = read(log).split("\"workspace.leased\"", -1).length;
        admin.delete(PLAN, "lease", workspace, null);
        await("leased again", log, () -> read(log).split("\"workspace.leased\"", -1).length > leased);
        awaitIdle(log, List.of(workspace));
        runner.destroy();
        assertThat(runner.waitFor(30, TimeUnit.SECONDS)).isTrue();
    }

    private static void bind(String task, String workspace) {
        ObjectNode binding = Json.mapper().createObjectNode().put("workspace", workspace);
        admin.patch(PLAN, "task", task, binding, null);
    }

    private static Resource taskrunOf(String task) {
        return admin.list(ListOptions.of(PLAN, "taskrun")).items().stream()
                .filter(run -> task.equals(run.additionalProperties().get("task")))
                .findFirst()
                .orElseThrow();
    }

    private static String phaseOf(String task) {
        return admin.list(ListOptions.of(PLAN, "taskrun")).items().stream()
                .filter(run -> task.equals(run.additionalProperties().get("task")))
                .map(run -> String.valueOf(run.additionalProperties().get("phase")))
                .findFirst()
                .orElse(null);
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
    private static void createPlan(String adminToken, String plan) throws IOException, InterruptedException {
        HttpRequest request = HttpRequest.newBuilder(URI.create(serverUrl + "/api/v1/plans"))
                .header("Authorization", "Bearer " + adminToken)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("{\"id\":\"" + plan + "\"}"))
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
