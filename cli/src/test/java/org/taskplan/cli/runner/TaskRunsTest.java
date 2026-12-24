package org.taskplan.cli.runner;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.taskplan.client.Json;
import org.taskplan.client.api.ApiClient.ListOptions;
import org.taskplan.client.api.ApiException;
import org.taskplan.client.api.ListPage;
import org.taskplan.client.model.Resource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

class TaskRunsTest {

    private static final String PLAN = "proj";
    private static final String POOL = "pool-a";
    private static final String WORKSPACE = "host1/pool-a/slot-1";
    private static final Instant NOW = Instant.parse("2026-12-22T10:00:00Z");

    @TempDir
    Path root;

    private RunnerTest.FakeApi api;
    private ByteArrayOutputStream stderr;

    @BeforeEach
    void setUp() {
        api = new RunnerTest.FakeApi();
        api.putWorkspacePhase(WORKSPACE, "idle");
        stderr = new ByteArrayOutputStream();
    }

    private TaskRuns taskRuns() {
        Runner.Config config = new Runner.Config(PLAN, POOL, 1, root, "host1", Map.of(), Duration.ofSeconds(6));
        Clock clock = Clock.fixed(NOW, ZoneOffset.UTC);
        return new TaskRuns(
                api,
                config,
                new RunnerLog(new PrintStream(stderr, true, StandardCharsets.UTF_8), clock),
                clock,
                new ShellExecutor(),
                "http://127.0.0.1:1",
                null,
                (workspace, run) -> {},
                () -> false,
                workspace -> true);
    }

    private Path slot() throws Exception {
        Path dir = root.resolve("slots").resolve("1");
        Files.createDirectories(dir);
        return dir;
    }

    /**
     * A server that drops every connection between {@code from} and {@code until} after a run started, as the HTTP client
     * reports it.
     */
    private static final class DroppingApi extends RunnerTest.FakeApi {

        private final Duration from;
        private final Duration until;
        private volatile long started;
        private volatile int dropped;

        DroppingApi(Duration from, Duration until) {
            this.from = from;
            this.until = until;
        }

        private void connect() {
            long since = System.nanoTime() - started;
            if (started != 0 && since >= from.toNanos() && since < until.toNanos()) {
                dropped++;
                throw new UncheckedIOException(new IOException("connection reset"));
            }
        }

        @Override
        public Resource get(String plan, String type, String id) {
            connect();
            return super.get(plan, type, id);
        }

        @Override
        public ListPage list(ListOptions options) {
            connect();
            return super.list(options);
        }

        @Override
        public Resource create(String plan, String type, ObjectNode body) {
            connect();
            return super.create(plan, type, body);
        }

        @Override
        public Resource patch(String plan, String type, String id, ObjectNode patch, Long expectedVersion) {
            connect();
            Resource patched = super.patch(plan, type, id, patch, expectedVersion);
            if (started == 0 && patch.has("startTime")) {
                started = System.nanoTime();
            }
            return patched;
        }

        @Override
        public Resource delete(String plan, String type, String id, Long expectedVersion) {
            connect();
            return super.delete(plan, type, id, expectedVersion);
        }
    }

    private DroppingApi droppingApi(Duration from, Duration until) {
        DroppingApi dropping = new DroppingApi(from, until);
        api = dropping;
        api.putWorkspacePhase(WORKSPACE, "idle");
        return dropping;
    }

    /** The outage covers heartbeats and an output upload, and ends before the lease TTL (6s). */
    @Test
    void aShortOutageDuringARunLeavesItRunning() throws Exception {
        DroppingApi dropping = droppingApi(Duration.ofMillis(1500), Duration.ofMillis(5500));
        createTask("t1", "unstarted", "echo hello; sleep 8");

        taskRuns().runOne(WORKSPACE, slot(), pool());

        assertThat(dropping.dropped).isPositive();
        assertThat(onlyTaskrun().additionalProperties()).containsEntry("phase", "succeeded");
        assertThat(api.get(PLAN, "task", "t1").additionalProperties()).containsEntry("status", "completed");
        assertThat(api.exists("lease", "t1")).isFalse();
    }

    @Test
    void anOutagePastTheLeaseTtlStopsTheRunAndReportsItOnceTheServerIsBack() throws Exception {
        droppingApi(Duration.ofSeconds(1), Duration.ofSeconds(10));
        createTask("t1", "unstarted", "sleep 60");
        long before = System.nanoTime();

        taskRuns().runOne(WORKSPACE, slot(), pool());

        assertThat(Duration.ofNanos(System.nanoTime() - before))
                .isBetween(Duration.ofSeconds(10), Duration.ofSeconds(40));
        Resource run = onlyTaskrun();
        assertThat(run.additionalProperties()).containsEntry("phase", "failed").containsEntry("reason", "stuck");
        assertThat(run.finalizers()).isNull();
        assertThat(api.get(PLAN, "task", "t1").additionalProperties()).containsEntry("status", "unstarted");
        assertThat(api.exists("lease", "t1")).isFalse();
        assertThat(api.get(PLAN, "workspace", WORKSPACE).additionalProperties().get("phase"))
                .isEqualTo("cleaning");
    }

    @Test
    void theReportOfARunIsRetriedUntilTheServerTakesIt() throws Exception {
        DroppingApi dropping = droppingApi(Duration.ofMillis(200), Duration.ofSeconds(4));
        createTask("t1", "unstarted", "sleep 1");

        taskRuns().runOne(WORKSPACE, slot(), pool());

        assertThat(dropping.dropped).isGreaterThan(1);
        assertThat(onlyTaskrun().additionalProperties()).containsEntry("phase", "succeeded");
        assertThat(api.get(PLAN, "task", "t1").additionalProperties()).containsEntry("status", "completed");
        assertThat(api.exists("lease", "t1")).isFalse();
        assertThat(api.get(PLAN, "workspace", WORKSPACE).additionalProperties().get("phase"))
                .isEqualTo("cleaning");
    }

    private static JsonNode pool() {
        ObjectNode pool = Json.mapper().createObjectNode();
        pool.putObject("template").put("baseRef", "main");
        return pool;
    }

    /** A task bound to the workspace, waiting to start. */
    private void createTask(String id, String status, String command) {
        createTask(id, status, command, null);
    }

    private void createTask(String id, String status, String command, String timeout) {
        ObjectNode body = Json.mapper().createObjectNode();
        body.put("id", id);
        body.put("title", id);
        body.put("spec", "s");
        body.put("shellCommand", command);
        body.put("status", status);
        body.put("workspace", WORKSPACE);
        if (timeout != null) {
            body.put("timeout", timeout);
        }
        api.create(PLAN, "task", body);
    }

    private Resource onlyTaskrun() {
        return api.list(new ListOptions(PLAN, "taskrun", true, null, null, 0, null))
                .items()
                .get(0);
    }

    private long taskruns() {
        return api.list(new ListOptions(PLAN, "taskrun", true, null, null, 0, null))
                .items()
                .size();
    }

    @Test
    void runsTheBoundTaskAndCompletesIt() throws Exception {
        createTask("t1", "unstarted", "echo hello; echo bye");

        taskRuns().runOne(WORKSPACE, slot(), pool());

        Resource task = api.get(PLAN, "task", "t1");
        assertThat(task.additionalProperties())
                .containsEntry("status", "completed")
                .containsEntry("closeReason", "done");
        assertThat((String) task.additionalProperties().get("outputSummary"))
                .contains("hello")
                .contains("bye");
        assertThat(task.additionalProperties().get("outputFiles")).isNotNull();
        assertThat(api.exists("lease", "t1")).isFalse();

        Resource run = onlyTaskrun();
        assertThat(run.additionalProperties())
                .containsEntry("phase", "succeeded")
                .containsEntry("exitCode", 0)
                .containsEntry("executor", "shell")
                .containsEntry("access", "readWrite")
                .containsEntry("workspace", WORKSPACE)
                .containsEntry("task", "t1")
                .containsEntry("command", "echo hello; echo bye");
        assertThat(run.additionalProperties()).containsKeys("startTime", "endTime");
        assertThat(run.finalizers()).isNull();
        assertThat(api.get(PLAN, "workspace", WORKSPACE).additionalProperties().get("phase"))
                .isEqualTo("cleaning");
        assertThat(Files.readString(root.resolve("runs").resolve(run.id().replace(':', '-') + ".log")))
                .contains("hello");
    }

    /** Any agent may write {@code spec}: it must never reach a shell. */
    @Test
    void theSpecIsNeverExecuted() throws Exception {
        ObjectNode body = Json.mapper().createObjectNode();
        body.put("id", "t1");
        body.put("title", "t1");
        body.put("spec", "touch pwned");
        body.put("status", "unstarted");
        body.put("workspace", WORKSPACE);
        api.create(PLAN, "task", body);
        Path dir = slot();

        taskRuns().runOne(WORKSPACE, dir, pool());

        assertThat(dir.resolve("pwned")).doesNotExist();
        assertThat(taskruns()).isZero();
        assertThat(api.exists("lease", "t1")).isFalse();
        assertThat(api.get(PLAN, "task", "t1").additionalProperties()).containsEntry("status", "unstarted");
    }

    @Test
    void aTaskWithoutShellCommandIsWarnedAboutOnce() throws Exception {
        createTask("t1", "unstarted", "");
        createTask("done", "completed", "");
        TaskRuns runs = taskRuns();

        runs.runOne(WORKSPACE, slot(), pool());
        runs.runOne(WORKSPACE, slot(), pool());

        assertThat(stderr.toString(StandardCharsets.UTF_8).lines().filter(line -> line.contains("task.skipped")))
                .singleElement()
                .asString()
                .contains("\"level\":\"warn\"", "\"task\":\"t1\"", "shellCommand");
    }

    @Test
    void pullOneWarnsOnlyAboutSelectingTasksWithoutShellCommand() throws Exception {
        api = new RunnerTest.FakeApi();
        ObjectNode workspace = Json.mapper().createObjectNode();
        workspace.put("id", WORKSPACE);
        workspace.put("phase", "idle");
        workspace.putObject("labels").put("pool", POOL);
        api.create(PLAN, "workspace", workspace);
        for (String id : List.of("mine", "elsewhere")) {
            ObjectNode body = Json.mapper().createObjectNode();
            body.put("id", id);
            body.put("title", id);
            body.put("spec", "s");
            body.putObject("workspaceSelector").put("pool", id.equals("mine") ? POOL : "pool-b");
            api.create(PLAN, "task", body);
        }
        TaskRuns runs = taskRuns();

        runs.pullOne(WORKSPACE, slot(), pool());
        runs.pullOne(WORKSPACE, slot(), pool());

        assertThat(stderr.toString(StandardCharsets.UTF_8).lines().filter(line -> line.contains("task.skipped")))
                .singleElement()
                .asString()
                .contains("\"task\":\"mine\"");
        assertThat(taskruns()).isZero();
    }

    /** The command is the one of the task as read under the lease, not the one listed before. */
    @Test
    void aCommandClearedAfterTheListIsNotRun() throws Exception {
        api = new RunnerTest.FakeApi() {
            @Override
            public synchronized Resource create(String plan, String type, ObjectNode body) {
                Resource created = super.create(plan, type, body);
                if (type.equals("lease")) {
                    super.patch(
                            plan, "task", "t1", Json.mapper().createObjectNode().put("shellCommand", ""), null);
                }
                return created;
            }
        };
        api.putWorkspacePhase(WORKSPACE, "idle");
        createTask("t1", "unstarted", "touch stale");
        Path dir = slot();

        taskRuns().runOne(WORKSPACE, dir, pool());

        assertThat(dir.resolve("stale")).doesNotExist();
        assertThat(taskruns()).isZero();
        assertThat(api.exists("lease", "t1")).isFalse();
    }

    @Test
    void outputFilesAreTheFilesChangedInTheSlotAgainstTheBaseRef() throws Exception {
        Path dir = root.resolve("repo");
        Files.createDirectories(dir);
        git(dir, "init", "-q", "-b", "main");
        Files.writeString(dir.resolve("README.md"), "base\n");
        git(dir, "add", "README.md");
        git(dir, "-c", "user.name=t", "-c", "user.email=t@example.org", "commit", "-q", "-m", "base");
        // As a slot is: detached at the base commit, with no local branch of the base ref.
        git(dir, "checkout", "-q", "--detach");
        git(dir, "branch", "-q", "-D", "main");
        createTask("t1", "unstarted", "echo hello > made.txt");

        taskRuns().runOne(WORKSPACE, dir, pool());

        assertThat(api.get(PLAN, "task", "t1").additionalProperties()).containsEntry("status", "completed");
        Object files = api.get(PLAN, "task", "t1").additionalProperties().get("outputFiles");
        assertThat(String.valueOf(files)).contains("made.txt");
    }

    private static void git(Path dir, String... args) throws Exception {
        List<String> command = new ArrayList<>(List.of("git", "-C", dir.toString()));
        command.addAll(List.of(args));
        Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertThat(process.waitFor()).as("git %s: %s", List.of(args), output).isZero();
    }

    @Test
    void aFailingCommandPutsTheTaskBackAndUnbindsIt() throws Exception {
        createTask("t1", "unstarted", "echo nope; exit 3");

        taskRuns().runOne(WORKSPACE, slot(), pool());

        Resource task = api.get(PLAN, "task", "t1");
        assertThat(task.additionalProperties())
                .containsEntry("status", "unstarted")
                .doesNotContainKey("workspace");
        assertThat(api.exists("lease", "t1")).isFalse();
        assertThat(onlyTaskrun().additionalProperties())
                .containsEntry("phase", "failed")
                .containsEntry("reason", "error")
                .containsEntry("exitCode", 3);
        assertThat(api.get(PLAN, "workspace", WORKSPACE).additionalProperties().get("phase"))
                .isEqualTo("cleaning");
    }

    @Test
    void aRunPastItsTimeoutIsKilledAndFailsWithReasonTimeout() throws Exception {
        createTask("t1", "unstarted", "sleep 60", "PT1S");

        taskRuns().runOne(WORKSPACE, slot(), pool());

        assertThat(onlyTaskrun().additionalProperties())
                .containsEntry("phase", "failed")
                .containsEntry("reason", "timeout");
        Resource task = api.get(PLAN, "task", "t1");
        assertThat(task.additionalProperties())
                .containsEntry("status", "unstarted")
                .doesNotContainKey("workspace");
        assertThat(api.exists("lease", "t1")).isFalse();
    }

    @Test
    void aBusyWorkspaceRunsNothing() throws Exception {
        api.putWorkspacePhase(WORKSPACE, "cleaning");
        createTask("t1", "unstarted", "echo hello");

        taskRuns().runOne(WORKSPACE, slot(), pool());

        assertThat(api.get(PLAN, "task", "t1").additionalProperties()).containsEntry("status", "unstarted");
        assertThat(api.exists("lease", "t1")).isFalse();
        assertThat(taskruns()).isZero();
    }

    @Test
    void aTaskLeasedByAnotherRunnerIsNotClaimed() throws Exception {
        createTask("t1", "unstarted", "echo hello");
        api.putLease("t1", "someone-else");

        taskRuns().runOne(WORKSPACE, slot(), pool());

        assertThat(api.get(PLAN, "task", "t1").additionalProperties()).containsEntry("status", "unstarted");
        assertThat(taskruns()).isZero();
        assertThat(api.get(PLAN, "workspace", WORKSPACE).additionalProperties().get("phase"))
                .isEqualTo("idle");
    }

    @Test
    void deletingTheTaskrunStopsItsRunAndKeepsTheFinalizer() throws Exception {
        assertADeleteStopsTheRun("taskrun");

        assertThat(onlyTaskrun().finalizers()).containsExactly("runner.taskplan/cleanup");
    }

    @Test
    void deletingTheWorkspaceStopsItsRunAndKeepsItsFinalizer() throws Exception {
        api.putWorkspaceWithFinalizer(WORKSPACE, "idle");

        assertADeleteStopsTheRun("workspace");

        assertThat(api.get(PLAN, "workspace", WORKSPACE).finalizers()).containsExactly("runner.taskplan/cleanup");
        // The run is over and is not being deleted itself.
        assertThat(onlyTaskrun().finalizers()).isNull();
    }

    /** Deletes the taskrun or the workspace while a long command runs. */
    private void assertADeleteStopsTheRun(String type) throws Exception {
        createTask("t1", "unstarted", "touch running; sleep 60");
        Path dir = slot();
        TaskRuns runs = taskRuns();
        JsonNode pool = pool();
        Thread runner = Thread.ofVirtual().start(() -> {
            try {
                runs.runOne(WORKSPACE, dir, pool);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        while (!Files.exists(dir.resolve("running")) && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        assertThat(onlyTaskrun().finalizers()).containsExactly("runner.taskplan/cleanup");

        api.delete(PLAN, type, type.equals("taskrun") ? onlyTaskrun().id() : WORKSPACE, null);

        assertThat(runner.join(Duration.ofSeconds(30))).isTrue();
        Resource run = onlyTaskrun();
        assertThat(run.additionalProperties())
                .containsEntry("phase", "canceled")
                .containsEntry("reason", "canceled");
        assertThat(api.get(PLAN, "task", "t1").additionalProperties()).containsEntry("status", "unstarted");
        assertThat(api.exists("lease", "t1")).isFalse();
        assertThat(api.get(PLAN, "workspace", WORKSPACE).additionalProperties()).containsEntry("phase", "cleaning");
    }

    /** The process dies as soon as the task is started. */
    @Test
    void aStartedTaskAlreadyHasItsPendingTaskrun() throws Exception {
        api = new RunnerTest.FakeApi() {
            @Override
            public synchronized Resource patch(
                    String plan, String type, String id, ObjectNode patch, Long expectedVersion) {
                Resource patched = super.patch(plan, type, id, patch, expectedVersion);
                if (type.equals("task")) {
                    throw new IllegalStateException("killed");
                }
                return patched;
            }
        };
        api.putWorkspacePhase(WORKSPACE, "idle");
        createTask("t1", "unstarted", "echo hello");
        Path dir = slot();

        assertThatThrownBy(() -> taskRuns().runOne(WORKSPACE, dir, pool())).hasMessage("killed");

        assertThat(api.get(PLAN, "task", "t1").additionalProperties()).containsEntry("status", "started");
        assertThat(onlyTaskrun().additionalProperties())
                .containsEntry("task", "t1")
                .containsEntry("workspace", WORKSPACE)
                .containsEntry("phase", "pending");
    }

    @Test
    void aRefusedStartCancelsTheTaskrunAndReleasesTheClaim() throws Exception {
        api = new RunnerTest.FakeApi() {
            @Override
            public synchronized Resource patch(
                    String plan, String type, String id, ObjectNode patch, Long expectedVersion) {
                if (type.equals("task")) {
                    throw new ApiException(409, "version conflict", "");
                }
                return super.patch(plan, type, id, patch, expectedVersion);
            }
        };
        api.putWorkspacePhase(WORKSPACE, "idle");
        createTask("t1", "unstarted", "echo hello");

        taskRuns().runOne(WORKSPACE, slot(), pool());

        assertThat(api.get(PLAN, "task", "t1").additionalProperties()).containsEntry("status", "unstarted");
        assertThat(api.exists("lease", "t1")).isFalse();
        Resource run = onlyTaskrun();
        assertThat(run.additionalProperties()).containsEntry("phase", "canceled");
        assertThat(run.finalizers()).isNull();
    }

    /**
     * A server where another writer changes the task between the runner's read and the first patch that reports the run, and
     * which refuses the task patches that {@code refused} matches.
     */
    private void taskServer(boolean conflictOnce, Predicate<ObjectNode> refused) {
        api = new RunnerTest.FakeApi() {
            private boolean conflicted = !conflictOnce;

            @Override
            public synchronized Resource patch(
                    String plan, String type, String id, ObjectNode patch, Long expectedVersion) {
                if (type.equals("task")
                        && !"started".equals(patch.path("status").asString(""))) {
                    if (!conflicted) {
                        conflicted = true;
                        super.patch(
                                plan, type, id, Json.mapper().createObjectNode().put("title", "seen"), null);
                    }
                    if (refused.test(patch)) {
                        throw new ApiException(422, "refused by a hook", "");
                    }
                }
                return super.patch(plan, type, id, patch, expectedVersion);
            }
        };
        api.putWorkspacePhase(WORKSPACE, "idle");
    }

    private List<String> comments() {
        return api.list(new ListOptions(PLAN, "comment", true, null, null, 0, null)).items().stream()
                .map(comment -> (String) comment.additionalProperties().get("body"))
                .toList();
    }

    @Test
    void aCompletionMeetingAVersionConflictIsMadeAgain() throws Exception {
        taskServer(true, patch -> false);
        createTask("t1", "unstarted", "echo hello");

        taskRuns().runOne(WORKSPACE, slot(), pool());

        assertThat(api.get(PLAN, "task", "t1").additionalProperties())
                .containsEntry("status", "completed")
                .containsEntry("title", "seen");
        assertThat(comments()).isEmpty();
    }

    @Test
    void anUnclaimMeetingAVersionConflictIsMadeAgain() throws Exception {
        taskServer(true, patch -> false);
        createTask("t1", "unstarted", "exit 1");

        taskRuns().runOne(WORKSPACE, slot(), pool());

        assertThat(api.get(PLAN, "task", "t1").additionalProperties()).containsEntry("status", "unstarted");
    }

    @Test
    void aRefusedCompletionKeepsTheOutputsAndSetsTheTaskAsideForReview() throws Exception {
        taskServer(false, patch -> "completed".equals(patch.path("status").asString("")));
        createTask("t1", "unstarted", "echo hello");

        taskRuns().runOne(WORKSPACE, slot(), pool());

        Resource task = api.get(PLAN, "task", "t1");
        assertThat(task.additionalProperties()).containsEntry("status", "started");
        assertThat((String) task.additionalProperties().get("outputSummary")).contains("hello");
        assertThat(task.labels()).containsEntry("review", "required");
        assertThat(comments()).singleElement().asString().contains("refused by a hook");
        assertThat(api.exists("lease", "t1")).isFalse();
        assertThat(onlyTaskrun().additionalProperties()).containsEntry("phase", "succeeded");
    }

    @Test
    void outputsTheTaskDoesNotTakeAreKeptInTheComment() throws Exception {
        taskServer(false, patch -> patch.has("outputSummary"));
        createTask("t1", "unstarted", "echo hello");

        taskRuns().runOne(WORKSPACE, slot(), pool());

        Resource task = api.get(PLAN, "task", "t1");
        assertThat(task.additionalProperties())
                .containsEntry("status", "started")
                .doesNotContainKey("outputSummary");
        assertThat(task.labels()).containsEntry("review", "required");
        assertThat(comments()).singleElement().asString().contains("Output:", "hello");
    }

    /** A runner task: unbound, with a command and a workspace selector. */
    private void createRunnerTask(String id, String selectorPool, String boundTo) {
        ObjectNode body = Json.mapper().createObjectNode();
        body.put("id", id);
        body.put("title", id);
        body.put("spec", "s");
        body.put("shellCommand", "echo " + id + " > " + id + ".txt; echo " + id);
        body.putObject("workspaceSelector").put("pool", selectorPool);
        if (boundTo != null) {
            body.put("workspace", boundTo);
        }
        api.create(PLAN, "task", body);
    }

    @Test
    void pullOneClaimsOnlyUnboundTasksWhoseSelectorMatchesTheWorkspaceLabels() throws Exception {
        api = new RunnerTest.FakeApi();
        ObjectNode workspace = Json.mapper().createObjectNode();
        workspace.put("id", WORKSPACE);
        workspace.put("phase", "idle");
        workspace.putObject("labels").put("pool", POOL).put("os", "linux");
        api.create(PLAN, "workspace", workspace);
        createRunnerTask("mine", POOL, null);
        createRunnerTask("elsewhere", "pool-b", null);
        createRunnerTask("bound", POOL, "host2/pool-a/slot-1");

        taskRuns().pullOne(WORKSPACE, slot(), pool());

        Resource mine = api.get(PLAN, "task", "mine");
        assertThat(mine.additionalProperties())
                .containsEntry("status", "completed")
                .containsEntry("closeReason", "done");
        assertThat(mine.additionalProperties()).doesNotContainKey("workspace");
        assertThat(api.exists("lease", "mine")).isFalse();
        assertThat(onlyTaskrun().additionalProperties())
                .containsEntry("task", "mine")
                .containsEntry("workspace", WORKSPACE)
                .containsEntry("phase", "succeeded");
        assertThat(api.get(PLAN, "task", "elsewhere").additionalProperties()).doesNotContainKey("status");
        assertThat(api.get(PLAN, "task", "bound").additionalProperties())
                .containsEntry("workspace", "host2/pool-a/slot-1")
                .doesNotContainKey("status");
    }

    @Test
    void pullOneDoesNothingWhenTheWorkspaceIsNotIdle() throws Exception {
        api = new RunnerTest.FakeApi();
        ObjectNode workspace = Json.mapper().createObjectNode();
        workspace.put("id", WORKSPACE);
        workspace.put("phase", "busy");
        workspace.putObject("labels").put("pool", POOL);
        api.create(PLAN, "workspace", workspace);
        createRunnerTask("mine", POOL, null);

        taskRuns().pullOne(WORKSPACE, slot(), pool());

        assertThat(api.get(PLAN, "task", "mine").additionalProperties()).doesNotContainKey("status");
        assertThat(taskruns()).isZero();
    }

    @Test
    void selectsNeedsANonEmptySelectorAllOfWhoseEntriesMatchTheLabels() {
        Map<String, String> labels = Map.of("pool", POOL, "os", "linux");
        assertThat(TaskRuns.selects(taskWithSelector(Map.of("pool", POOL)), labels))
                .isTrue();
        assertThat(TaskRuns.selects(taskWithSelector(Map.of("pool", POOL, "os", "linux")), labels))
                .isTrue();
        assertThat(TaskRuns.selects(taskWithSelector(Map.of("pool", "pool-b")), labels))
                .isFalse();
        assertThat(TaskRuns.selects(taskWithSelector(Map.of("pool", POOL, "arch", "x86_64")), labels))
                .isFalse();
        assertThat(TaskRuns.selects(taskWithSelector(Map.of()), labels)).isFalse();
        assertThat(TaskRuns.selects(taskWithSelector(null), labels)).isFalse();
    }

    private static Resource taskWithSelector(Map<String, String> selector) {
        Map<String, Object> fields = new java.util.LinkedHashMap<>();
        if (selector != null) {
            fields.put("workspaceSelector", selector);
        }
        return new Resource("task", PLAN, "t", null, null, null, null, null, null, null, null, null, null, fields);
    }
}
