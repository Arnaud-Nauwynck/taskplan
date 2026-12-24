package org.taskplan.cli.runner;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.ByteArrayOutputStream;
import java.io.InterruptedIOException;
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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.taskplan.client.Json;
import org.taskplan.client.api.ApiClient;
import org.taskplan.client.api.ApiClient.ApiWatch;
import org.taskplan.client.api.ApiClient.ListOptions;
import org.taskplan.client.api.ApiClient.WatchOptions;
import org.taskplan.client.api.ApiException;
import org.taskplan.client.api.ListPage;
import org.taskplan.client.api.WatchItem;
import org.taskplan.client.model.Resource;
import tools.jackson.databind.node.ObjectNode;

class RunnerTest {

    private static final String PLAN = "proj";
    private static final String POOL = "pool-a";
    private static final String HOST = "host1";
    private static final Instant NOW = Instant.parse("2026-12-22T10:00:00Z");

    private FakeApi api;
    private ByteArrayOutputStream stderr;
    private Runner runner;
    private final FakeProvisioner provisioner = new FakeProvisioner();

    @BeforeEach
    void setUp() {
        api = new FakeApi();
        api.putPool(POOL);
        stderr = new ByteArrayOutputStream();
    }

    private Runner runner(int slots, String host) {
        Runner.Config config = new Runner.Config(
                PLAN, POOL, slots, Path.of("/var/lib/taskplan"), host, Map.of("gpu", "false"), Duration.ofSeconds(90));
        Clock clock = Clock.fixed(NOW, ZoneOffset.UTC);
        return new Runner(
                api,
                config,
                new RunnerLog(new PrintStream(stderr, true, StandardCharsets.UTF_8), clock),
                clock,
                provisioner);
    }

    private String logs() {
        return stderr.toString(StandardCharsets.UTF_8);
    }

    @Test
    void startRegistersOneWorkspacePerSlotAndTakesItsLease() {
        runner = runner(2, HOST);

        runner.start();

        assertThat(runner.heldWorkspaces()).containsExactlyInAnyOrder("host1/pool-a/slot-1", "host1/pool-a/slot-2");
        Resource workspace = api.get(PLAN, "workspace", "host1/pool-a/slot-1");
        assertThat(workspace.additionalProperties())
                .containsEntry("host", HOST)
                .containsEntry("path", "/var/lib/taskplan/slots/1")
                .containsEntry("repository", "git@example.org:repo.git")
                .containsEntry("baseRef", "main");
        assertThat(workspace.labels())
                .containsEntry("team", "core")
                .containsEntry("pool", POOL)
                .containsEntry("gpu", "false");
        Resource lease = api.get(PLAN, "lease", "host1/pool-a/slot-1");
        assertThat(lease.additionalProperties())
                .containsEntry("resourceType", "workspace")
                .containsEntry("holder", FakeApi.PRINCIPAL)
                .containsEntry("ttl", "PT1M30S");
        assertThat(logs()).contains("\"event\":\"runner.started\"");
        runner.shutdown();
    }

    @Test
    void heartbeatRenewsLeasesAndMirrorsLastHeartbeatTime() {
        runner = runner(1, HOST);
        runner.start();

        runner.heartbeat();

        Resource workspace = api.get(PLAN, "workspace", "host1/pool-a/slot-1");
        assertThat(workspace.additionalProperties()).containsEntry("lastHeartbeatTime", NOW.toString());
        assertThat(api.patches("lease", "host1/pool-a/slot-1")).isEqualTo(1);
        assertThat(runner.heldWorkspaces()).containsExactly("host1/pool-a/slot-1");
        runner.shutdown();
    }

    @Test
    void expiredLeaseIsTakenAgain() {
        runner = runner(1, HOST);
        runner.start();
        api.remove("lease", "host1/pool-a/slot-1");

        runner.heartbeat();

        assertThat(api.get(PLAN, "lease", "host1/pool-a/slot-1").additionalProperties())
                .containsEntry("holder", FakeApi.PRINCIPAL);
        assertThat(runner.heldWorkspaces()).containsExactly("host1/pool-a/slot-1");
        runner.shutdown();
    }

    @Test
    void leaseHeldByAnotherPrincipalIsLost() {
        runner = runner(1, HOST);
        runner.start();
        api.setHolder("lease", "host1/pool-a/slot-1", "someone-else");

        runner.heartbeat();

        assertThat(runner.heldWorkspaces()).isEmpty();
        assertThat(logs()).contains("\"event\":\"lease.lost\"");
        runner.shutdown();
    }

    /** A runner with a heartbeat of one second, which takes a slot again almost at once. */
    private Runner quickRunner(int slots) {
        Runner.Config config = new Runner.Config(
                PLAN, POOL, slots, Path.of("/var/lib/taskplan"), HOST, Map.of(), Duration.ofSeconds(3));
        Clock clock = Clock.fixed(NOW, ZoneOffset.UTC);
        Runner quick = new Runner(
                api,
                config,
                new RunnerLog(new PrintStream(stderr, true, StandardCharsets.UTF_8), clock),
                clock,
                provisioner);
        quick.retryDelay = Duration.ofMillis(20);
        return quick;
    }

    private static void eventually(BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        while (!condition.getAsBoolean() && System.nanoTime() < deadline) {
            Thread.sleep(20);
        }
        assertThat(condition.getAsBoolean()).isTrue();
    }

    @Test
    void aLostLeaseIsTakenAgainOnceFree() throws InterruptedException {
        runner = quickRunner(1);
        runner.start();
        api.setHolder("lease", "host1/pool-a/slot-1", "someone-else");
        eventually(() -> runner.heldWorkspaces().isEmpty());

        api.remove("lease", "host1/pool-a/slot-1");

        eventually(() -> runner.heldWorkspaces().contains("host1/pool-a/slot-1"));
        runner.shutdown();
    }

    @Test
    void aSlotThatFailedAtStartIsRetried() throws InterruptedException {
        String second = "host1/pool-a/slot-2";
        api.putWorkspace(second, "other-host");
        runner = quickRunner(2);
        runner.start();
        assertThat(runner.heldWorkspaces()).containsExactly("host1/pool-a/slot-1");

        api.remove("workspace", second);

        eventually(() -> runner.heldWorkspaces().contains(second));
        runner.shutdown();
    }

    @Test
    void theSlotOfADeletedWorkspaceIsRegisteredAgain() throws InterruptedException {
        String slot = "host1/pool-a/slot-1";
        runner = quickRunner(1);
        runner.start();
        eventually(() -> logs().contains("\"event\":\"workspace.provisioned\""));

        api.delete(PLAN, "workspace", slot, null);

        eventually(() -> logs().contains("\"event\":\"workspace.finalized\""));
        eventually(() -> runner.heldWorkspaces().contains(slot)
                && api.exists("workspace", slot)
                && api.get(PLAN, "workspace", slot).deletionTime() == null);
        runner.shutdown();
    }

    @Test
    void aRunnerWithNoSlotLeftIsReported() throws InterruptedException {
        runner = quickRunner(1);
        runner.start();
        CountDownLatch reported = new CountDownLatch(1);
        Thread.ofVirtual().start(() -> {
            try {
                runner.awaitNoSlotLeft();
                reported.countDown();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });

        api.setHolder("lease", "host1/pool-a/slot-1", "someone-else");

        assertThat(reported.await(10, TimeUnit.SECONDS)).isTrue();
        assertThat(logs()).contains("\"event\":\"runner.noSlot\"");
        runner.shutdown();
    }

    @Test
    void restartRenewsTheLeaseItAlreadyHolds() {
        api.putLease("host1/pool-a/slot-1", FakeApi.PRINCIPAL);
        runner = runner(1, HOST);

        runner.start();

        assertThat(runner.heldWorkspaces()).containsExactly("host1/pool-a/slot-1");
        assertThat(api.patches("lease", "host1/pool-a/slot-1")).isEqualTo(1);
        runner.shutdown();
    }

    @Test
    void workspaceOfAnotherHostIsNotAdopted() {
        api.putWorkspace("host1/pool-a/slot-1", "other-host");
        runner = runner(1, HOST);

        assertThatThrownBy(() -> runner.start()).isInstanceOf(IllegalStateException.class);
        assertThat(logs()).contains("\"event\":\"workspace.foreign\"");
    }

    @Test
    void startFailsWhenThePoolDoesNotExist() {
        runner = runner(1, HOST);
        api.removePool();

        assertThatThrownBy(() -> runner.start())
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("workspace-pool");
    }

    @Test
    void shutdownDrainsWorkspacesAndReleasesLeases() {
        runner = runner(2, HOST);
        runner.start();

        runner.shutdown();

        assertThat(api.get(PLAN, "workspace", "host1/pool-a/slot-1").additionalProperties())
                .containsEntry("phase", "draining");
        assertThat(api.get(PLAN, "workspace", "host1/pool-a/slot-2").additionalProperties())
                .containsEntry("phase", "draining");
        assertThat(api.exists("lease", "host1/pool-a/slot-1")).isFalse();
        assertThat(api.exists("lease", "host1/pool-a/slot-2")).isFalse();
        assertThat(runner.heldWorkspaces()).isEmpty();
        runner.shutdown();
    }

    @Test
    void boundTaskIsSeenByTheSlotInformer() throws InterruptedException {
        api.putTask("task-1", "host1/pool-a/slot-1");
        runner = runner(1, HOST);

        runner.start();

        long deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
        while (!logs().contains("\"event\":\"task.bound\"") && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        assertThat(logs()).contains("\"event\":\"task.bound\"").contains("\"task\":\"task-1\"");
        runner.shutdown();
    }

    private static final String SLOT_1 = "host1/pool-a/slot-1";

    private Object fieldOfSlot1(String name) {
        return api.get(PLAN, "workspace", SLOT_1).additionalProperties().get(name);
    }

    private void awaitPhase(String phase) throws InterruptedException {
        long deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
        while (!phase.equals(fieldOfSlot1("phase")) && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        assertThat(fieldOfSlot1("phase")).isEqualTo(phase);
    }

    private void set(String name, Object value) {
        ObjectNode patch = Json.mapper().createObjectNode();
        patch.set(name, Json.mapper().valueToTree(value));
        api.patch(PLAN, "workspace", SLOT_1, patch, null);
    }

    @Test
    void newWorkspaceIsProvisionedThenIdle() throws InterruptedException {
        runner = runner(1, HOST);

        runner.start();

        awaitPhase("idle");
        assertThat(provisioner.provisioned).hasValue(1);
        runner.reconcile(SLOT_1);
        assertThat(provisioner.provisioned).hasValue(1);
        runner.shutdown();
    }

    @Test
    void failedProvisioningIsBrokenUntilThePoolChanges() throws InterruptedException {
        provisioner.failure = "setup command 1 failed (exit code 3)";
        runner = runner(1, HOST);
        runner.start();
        awaitPhase("broken");
        assertThat(fieldOfSlot1("message")).isEqualTo("setup command 1 failed (exit code 3)");

        runner.reconcile(SLOT_1);
        assertThat(provisioner.provisioned).hasValue(1);

        provisioner.failure = null;
        api.setTemplate(POOL, "setupCommands", List.of("true"));
        runner.reconcile(SLOT_1);
        assertThat(fieldOfSlot1("phase")).isEqualTo("idle");
        assertThat(fieldOfSlot1("message")).isNull();
        assertThat(provisioner.provisioned).hasValue(2);
        runner.shutdown();
    }

    @Test
    void changedSparsePathsReprovisionAnIdleWorkspaceOnly() throws InterruptedException {
        runner = runner(1, HOST);
        runner.start();
        awaitPhase("idle");
        set("phase", "busy");
        api.setTemplate(POOL, "sparsePaths", List.of("services/api"));

        runner.reconcile(SLOT_1);
        assertThat(provisioner.provisioned).hasValue(1);

        set("usage", Map.of("readOnly", List.of("2026-12-22:1")));
        set("phase", "idle");
        runner.reconcile(SLOT_1);
        assertThat(provisioner.provisioned).hasValue(1);

        set("usage", Map.of());
        runner.reconcile(SLOT_1);
        assertThat(fieldOfSlot1("sparsePaths")).isEqualTo(List.of("services/api"));
        assertThat(fieldOfSlot1("phase")).isEqualTo("idle");
        assertThat(provisioner.provisioned).hasValue(2);
        runner.shutdown();
    }

    @Test
    void maxReusesForcesAReprovision() throws InterruptedException {
        runner = runner(1, HOST);
        runner.start();
        awaitPhase("idle");
        api.setPoolField(POOL, "maxReuses", 2);

        set("reuseCount", 1);
        runner.reconcile(SLOT_1);
        assertThat(provisioner.provisioned).hasValue(1);

        set("reuseCount", 2);
        runner.reconcile(SLOT_1);
        assertThat(provisioner.provisioned).hasValue(2);
        assertThat(fieldOfSlot1("reuseCount")).isEqualTo(0);
        runner.shutdown();
    }

    @Test
    void restartReactivatesADrainedWorkspaceWithoutANewCheckout() throws InterruptedException {
        runner = runner(1, HOST);
        runner.start();
        awaitPhase("idle");
        runner.shutdown();

        runner = runner(1, HOST);
        runner.start();

        awaitPhase("idle");
        assertThat(provisioner.provisioned).hasValue(1);
        assertThat(fieldOfSlot1("drainReason")).isNull();
        runner.shutdown();
    }

    @Test
    void shutdownMarksItsDrainButNotOneSomeoneElseStarted() throws InterruptedException {
        runner = runner(2, HOST);
        runner.start();
        awaitPhase("idle");
        set("phase", "draining");

        runner.shutdown();

        assertThat(fieldOfSlot1("drainReason")).isNull();
        assertThat(api.get(PLAN, "workspace", "host1/pool-a/slot-2").additionalProperties())
                .containsEntry("phase", "draining")
                .containsEntry("drainReason", "runnerShutdown");
    }

    @Test
    void shutdownInterruptsProvisioningAndDrains() throws InterruptedException {
        provisioner.block = true;
        runner = runner(1, HOST);
        runner.start();
        assertThat(provisioner.entered.await(5, TimeUnit.SECONDS)).isTrue();

        runner.shutdown();

        assertThat(fieldOfSlot1("phase")).isEqualTo("draining");
        assertThat(provisioner.current).isEmpty();
    }

    @Test
    void shutdownDuringARunReportsItBeforeDraining(@TempDir Path root) throws Exception {
        Files.createDirectories(root.resolve("slots/1"));
        api.create(
                PLAN,
                "task",
                Json.mapper()
                        .createObjectNode()
                        .put("id", "task-1")
                        .put("status", "unstarted")
                        .put("shellCommand", "touch running; sleep 60")
                        .put("workspace", SLOT_1));
        Clock clock = Clock.fixed(NOW, ZoneOffset.UTC);
        runner = new Runner(
                api,
                new Runner.Config(PLAN, POOL, 1, root, HOST, Map.of(), Duration.ofSeconds(90)),
                new RunnerLog(new PrintStream(stderr, true, StandardCharsets.UTF_8), clock),
                clock,
                provisioner,
                "http://127.0.0.1:1",
                null);
        runner.start();
        long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        while (!Files.exists(root.resolve("slots/1/running")) && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        assertThat(root.resolve("slots/1/running")).exists();

        runner.shutdown();

        assertThat(fieldOfSlot1("phase")).isEqualTo("draining");
        assertThat(api.list(new ListOptions(PLAN, "taskrun", true, null, null, 0, null))
                        .items())
                .singleElement()
                .satisfies(run -> assertThat(run.additionalProperties()).containsEntry("phase", "canceled"));
        assertThat(api.get(PLAN, "task", "task-1").additionalProperties())
                .containsEntry("status", "unstarted")
                .doesNotContainKey("workspace");
        assertThat(api.exists("lease", "task-1")).isFalse();
    }

    /** A runner that runs tasks, with a periodic pass every 30 s: much longer than the tests wait. */
    private Runner executingRunner(Path root) throws Exception {
        Files.createDirectories(root.resolve("slots/1"));
        Clock clock = Clock.fixed(NOW, ZoneOffset.UTC);
        return new Runner(
                api,
                new Runner.Config(PLAN, POOL, 1, root, HOST, Map.of(), Duration.ofSeconds(90)),
                new RunnerLog(new PrintStream(stderr, true, StandardCharsets.UTF_8), clock),
                clock,
                provisioner,
                "http://127.0.0.1:1",
                null);
    }

    private Resource createBoundTask(String id, String status) {
        return api.create(
                PLAN,
                "task",
                Json.mapper()
                        .createObjectNode()
                        .put("id", id)
                        .put("status", status)
                        .put("shellCommand", "true")
                        .put("workspace", SLOT_1));
    }

    private Object statusOf(String task) {
        return api.get(PLAN, "task", task).additionalProperties().get("status");
    }

    @Test
    void aBoundTaskThatBecomesRunnableIsStartedWithoutWaitingForThePeriodicPass(@TempDir Path root) throws Exception {
        BlockingQueue<WatchItem> events = new LinkedBlockingQueue<>();
        api = new FakeApi() {
            @Override
            public ApiWatch watch(WatchOptions options) {
                return new ApiWatch() {
                    @Override
                    public WatchItem next(Duration idle) throws InterruptedException {
                        WatchItem item = events.poll(idle.toMillis(), TimeUnit.MILLISECONDS);
                        return item == null ? new WatchItem.Idle() : item;
                    }

                    @Override
                    public void close() {}
                };
            }
        };
        api.putPool(POOL);
        runner = executingRunner(root);
        runner.start();
        awaitPhase("idle");
        Resource task = createBoundTask("task-1", "backlog");
        events.add(new WatchItem.Change("ADDED", task.version(), task));
        eventually(() -> logs().contains("\"event\":\"task.bound\""));

        ObjectNode patch = Json.mapper().createObjectNode().put("status", "unstarted");
        Resource ready = api.patch(PLAN, "task", "task-1", patch, null);
        events.add(new WatchItem.Change("MODIFIED", ready.version(), ready));

        eventually(() -> "completed".equals(statusOf("task-1")));
        runner.shutdown();
    }

    @Test
    void theNextBoundTaskStartsOnceTheWorkspaceIsCleanedAfterARun(@TempDir Path root) throws Exception {
        createBoundTask("task-1", "unstarted");
        createBoundTask("task-2", "unstarted");
        runner = executingRunner(root);

        runner.start();

        eventually(() -> "completed".equals(statusOf("task-1")) && "completed".equals(statusOf("task-2")));
        runner.shutdown();
    }

    @Test
    void shutdownUnbindsTheTasksThatHaveNotStarted() {
        api.putTask("queued", SLOT_1);
        api.create(
                PLAN,
                "task",
                Json.mapper()
                        .createObjectNode()
                        .put("id", "done")
                        .put("status", "completed")
                        .put("workspace", SLOT_1));
        runner = runner(1, HOST);
        runner.start();

        runner.shutdown();

        assertThat(api.get(PLAN, "task", "queued").additionalProperties()).doesNotContainKey("workspace");
        assertThat(api.get(PLAN, "task", "done").additionalProperties()).containsEntry("workspace", SLOT_1);
    }

    static class FakeProvisioner implements Provisioner {

        final AtomicInteger provisioned = new AtomicInteger();
        final CountDownLatch entered = new CountDownLatch(1);
        final Map<Integer, String> current = new ConcurrentHashMap<>();
        volatile String failure;
        volatile boolean block;

        private static String key(String workspace, Spec spec) {
            return workspace + spec.repository() + spec.sparsePaths() + spec.submodules();
        }

        /** The slots whose leftovers were killed, each with the number of cleanings done by then. */
        final List<String> killed = new CopyOnWriteArrayList<>();

        @Override
        public int killLeftovers(int slot) {
            killed.add(slot + " after " + cleaned.get() + " cleanings");
            return 0;
        }

        @Override
        public boolean isCurrent(int slot, String workspace, Spec spec) {
            return key(workspace, spec).equals(current.get(slot));
        }

        @Override
        public void provision(int slot, String workspace, Spec spec) throws ProvisionException, InterruptedException {
            current.remove(slot);
            provisioned.incrementAndGet();
            entered.countDown();
            if (block) {
                Thread.sleep(Duration.ofMinutes(1));
            }
            if (failure != null) {
                throw new ProvisionException(failure);
            }
            current.put(slot, key(workspace, spec));
        }

        final AtomicInteger cleaned = new AtomicInteger();
        final List<String> branches = new CopyOnWriteArrayList<>();
        volatile String cleanFailure;
        volatile Work work;

        @Override
        public Optional<Work> keep(int slot, Spec spec, String branch, String fallbackBranch) {
            branches.add(branch + " " + fallbackBranch);
            return Optional.ofNullable(work);
        }

        final List<Integer> removed = new CopyOnWriteArrayList<>();
        volatile String removeFailure;

        @Override
        public void remove(int slot) throws ProvisionException {
            if (removeFailure != null) {
                throw new ProvisionException(removeFailure);
            }
            current.remove(slot);
            removed.add(slot);
        }

        @Override
        public void clean(int slot, Spec spec) throws ProvisionException {
            if (cleanFailure != null) {
                throw new ProvisionException(cleanFailure);
            }
            cleaned.incrementAndGet();
        }
    }

    /** A read-write run of task 2026-12-22:7 that just released the workspace. */
    private void finishedRun() {
        api.create(
                PLAN,
                "task",
                Json.mapper().createObjectNode().put("id", "2026-12-22:7").put("status", "completed"));
        api.create(
                PLAN,
                "taskrun",
                Json.mapper()
                        .createObjectNode()
                        .put("id", "2026-12-22:8")
                        .put("workspace", SLOT_1)
                        .put("task", "2026-12-22:7")
                        .put("access", "readWrite"));
        set("phase", "cleaning");
    }

    @Test
    void cleaningKeepsTheDiffAsAnArtifactAndCountsAReuse(@TempDir Path dir) throws Exception {
        runner = runner(1, HOST);
        runner.start();
        awaitPhase("idle");
        Path diff = Files.writeString(dir.resolve("work.diff"), "diff --git a/x b/x\n");
        provisioner.work = new Provisioner.Work(null, diff);
        finishedRun();
        provisioner.branches.clear(); // the first provisioning looked too

        runner.reconcile(SLOT_1);

        assertThat(fieldOfSlot1("phase")).isEqualTo("idle");
        assertThat(fieldOfSlot1("reuseCount")).isEqualTo(1);
        assertThat(provisioner.cleaned).hasValue(1);
        assertThat(provisioner.branches)
                .containsExactly("taskplan/2026-12-22-7 taskplan/2026-12-22-7-run-2026-12-22-8");
        Resource artifact = api.list(ListOptions.of(PLAN, "artifact")).items().getFirst();
        assertThat(artifact.additionalProperties())
                .containsEntry("taskrun", "2026-12-22:8")
                .containsEntry("task", "2026-12-22:7")
                .containsEntry("kind", "diff")
                .containsEntry("content", "diff --git a/x b/x\n");
        assertThat(api.get(PLAN, "taskrun", "2026-12-22:8").additionalProperties())
                .containsEntry("outputRef", artifact.id());
        Object refs =
                api.get(PLAN, "task", "2026-12-22:7").additionalProperties().get("outputRefs");
        assertThat(Json.write(Json.mapper().valueToTree(refs), false))
                .contains("\"kind\":\"artifact\"", "\"ref\":\"" + artifact.id() + "\"");
        assertThat(diff).doesNotExist();
        runner.shutdown();
    }

    @Test
    void failedCleaningIsBrokenAndNotReprovisionedAtOnce() throws InterruptedException {
        runner = runner(1, HOST);
        runner.start();
        awaitPhase("idle");
        provisioner.cleanFailure = "git reset failed (exit code 128)";
        finishedRun();

        runner.reconcile(SLOT_1);
        runner.reconcile(SLOT_1);

        assertThat(fieldOfSlot1("phase")).isEqualTo("broken");
        assertThat(fieldOfSlot1("message")).isEqualTo("git reset failed (exit code 128)");
        assertThat(provisioner.provisioned).hasValue(1);
        runner.shutdown();
    }

    @Test
    void lastReuseReprovisionsInsteadOfCleaning() throws InterruptedException {
        runner = runner(1, HOST);
        runner.start();
        awaitPhase("idle");
        api.setPoolField(POOL, "maxReuses", 2);
        set("reuseCount", 1);
        finishedRun();
        provisioner.branches.clear();

        runner.reconcile(SLOT_1);

        assertThat(fieldOfSlot1("phase")).isEqualTo("idle");
        assertThat(fieldOfSlot1("reuseCount")).isEqualTo(0);
        assertThat(provisioner.provisioned).hasValue(2);
        // The work was looked for before the slot was deleted.
        assertThat(provisioner.branches).hasSize(1);
        assertThat(provisioner.cleaned).hasValue(0);
        runner.shutdown();
    }

    private static final String FINALIZER = "runner.taskplan/cleanup";

    private void idleRunner() throws InterruptedException {
        runner = runner(1, HOST);
        runner.start();
        awaitPhase("idle");
    }

    private void createTaskrun(String id, String phase) {
        ObjectNode body = Json.mapper()
                .createObjectNode()
                .put("id", id)
                .put("workspace", SLOT_1)
                .put("access", "readWrite")
                .put("phase", phase);
        body.putArray("finalizers").add(FINALIZER);
        api.create(PLAN, "taskrun", body);
    }

    @Test
    void registeredAndAdoptedWorkspacesCarryTheCleanupFinalizer() throws InterruptedException {
        api.putWorkspace("host1/pool-a/slot-2", HOST);
        runner = runner(2, HOST);

        runner.start();
        runner.reconcile(SLOT_1);
        runner.reconcile("host1/pool-a/slot-2");

        assertThat(api.get(PLAN, "workspace", SLOT_1).finalizers()).containsExactly(FINALIZER);
        assertThat(api.get(PLAN, "workspace", "host1/pool-a/slot-2").finalizers())
                .containsExactly(FINALIZER);
        runner.shutdown();
    }

    @Test
    void aDeletedWorkspaceIsCleanedBeforeItGoes() throws InterruptedException {
        idleRunner();
        finishedRun();
        provisioner.branches.clear();
        api.delete(PLAN, "workspace", SLOT_1, null);
        assertThat(api.exists("workspace", SLOT_1)).isTrue();

        runner.reconcile(SLOT_1);

        assertThat(provisioner.branches)
                .containsExactly("taskplan/2026-12-22-7 taskplan/2026-12-22-7-run-2026-12-22-8");
        assertThat(provisioner.removed).containsExactly(1);
        assertThat(api.exists("workspace", SLOT_1)).isFalse();
        assertThat(api.exists("lease", SLOT_1)).isFalse();
        assertThat(runner.heldWorkspaces()).isEmpty();
        runner.heartbeat();
        assertThat(api.exists("lease", SLOT_1)).isFalse();
        runner.shutdown();
    }

    @Test
    void cleanupFinishesWhenTheLeaseAndThePoolAreAlreadyGone() throws InterruptedException {
        idleRunner();
        api.delete(PLAN, "workspace", SLOT_1, null);
        api.remove("lease", SLOT_1);
        api.removePool();

        runner.reconcile(SLOT_1);

        assertThat(provisioner.removed).containsExactly(1);
        assertThat(api.exists("workspace", SLOT_1)).isFalse();
        assertThat(api.exists("lease", SLOT_1)).isFalse();
        runner.shutdown();
    }

    @Test
    void theFinalizerStaysUntilTheSlotIsRemoved() throws InterruptedException {
        idleRunner();
        provisioner.removeFailure = "permission denied";
        api.delete(PLAN, "workspace", SLOT_1, null);

        runner.reconcile(SLOT_1);

        assertThat(api.get(PLAN, "workspace", SLOT_1).finalizers()).containsExactly(FINALIZER);
        assertThat(runner.heldWorkspaces()).containsExactly(SLOT_1);
        assertThat(logs()).contains("\"event\":\"workspace.finalize.failed\"");

        provisioner.removeFailure = null;
        runner.reconcile(SLOT_1);
        assertThat(api.exists("workspace", SLOT_1)).isFalse();
        runner.shutdown();
    }

    @Test
    void theFinalizerOfAnEndedTaskrunIsRemoved() throws InterruptedException {
        idleRunner();
        createTaskrun("2026-12-22:8", "failed");

        runner.reconcile(SLOT_1);

        assertThat(api.get(PLAN, "taskrun", "2026-12-22:8").finalizers()).isNull();
        runner.shutdown();
    }

    @Test
    void aDeletedTaskrunGoesOnceItsWorkspaceIsClean() throws InterruptedException {
        idleRunner();
        createTaskrun("2026-12-22:8", "running");
        set("usage", Map.of("readWrite", "2026-12-22:8"));
        set("phase", "busy");
        api.delete(PLAN, "taskrun", "2026-12-22:8", null);

        runner.reconcile(SLOT_1); // gives the workspace back

        assertThat(fieldOfSlot1("phase")).isEqualTo("cleaning");
        assertThat(api.exists("taskrun", "2026-12-22:8")).isTrue();

        runner.reconcile(SLOT_1); // cleans, then lets the taskrun go

        assertThat(fieldOfSlot1("phase")).isEqualTo("idle");
        assertThat(provisioner.cleaned).hasValue(1);
        assertThat(api.exists("taskrun", "2026-12-22:8")).isFalse();
        runner.shutdown();
    }

    /** A run of a task claimed by a runner process that was killed: nothing was released. */
    private void orphanedRun(String boundTo) {
        api.create(
                PLAN,
                "task",
                Json.mapper()
                        .createObjectNode()
                        .put("id", "2026-12-22:7")
                        .put("status", "started")
                        .put("workspace", boundTo));
        api.create(
                PLAN,
                "lease",
                Json.mapper()
                        .createObjectNode()
                        .put("id", "2026-12-22:7")
                        .put("resourceType", "task")
                        .put("workspace", SLOT_1));
        createTaskrun("2026-12-22:8", "running");
        ObjectNode patch = Json.mapper().createObjectNode().put("task", "2026-12-22:7");
        api.patch(PLAN, "taskrun", "2026-12-22:8", patch, null);
        set("usage", Map.of("readWrite", "2026-12-22:8"));
        set("phase", "busy");
    }

    /** Restarts without a shutdown of the first runner, whose lease is still live. */
    private void restartAfterAKill(String boundTo) throws InterruptedException {
        idleRunner();
        Runner killed = runner;
        orphanedRun(boundTo);
        runner = runner(1, HOST);
        runner.start();
        awaitPhase("idle");
        runner.reconcile(SLOT_1); // waits for the first pass of the new runner to end
        killed.shutdown();
    }

    @Test
    void restartEndsTheRunLeftInABusyWorkspace() throws InterruptedException {
        restartAfterAKill(SLOT_1);

        // Once by each of the two runners, before the second one cleans.
        assertThat(provisioner.killed).containsExactly("1 after 0 cleanings", "1 after 0 cleanings");
        Resource run = api.get(PLAN, "taskrun", "2026-12-22:8");
        assertThat(run.additionalProperties())
                .containsEntry("phase", "failed")
                .containsEntry("reason", "stuck")
                .containsEntry("endTime", NOW.toString());
        assertThat(run.finalizers()).isNull();
        assertThat(api.get(PLAN, "task", "2026-12-22:7").additionalProperties())
                .containsEntry("status", "unstarted")
                .doesNotContainKey("workspace");
        assertThat(api.exists("lease", "2026-12-22:7")).isFalse();
        assertThat(provisioner.cleaned).hasValue(1);
        assertThat(provisioner.branches).contains("taskplan/2026-12-22-7 taskplan/2026-12-22-7-run-2026-12-22-8");
        assertThat(provisioner.provisioned).hasValue(1);
    }

    @Test
    void restartRequeuesATaskWhoseRunWasNotAdmittedYet() throws InterruptedException {
        idleRunner();
        Runner killed = runner;
        orphanedRun(SLOT_1);
        api.patch(
                PLAN,
                "taskrun",
                "2026-12-22:8",
                Json.mapper().createObjectNode().put("phase", "pending"),
                null);
        set("usage", null);
        set("phase", "idle");
        runner = runner(1, HOST);
        runner.start();
        runner.reconcile(SLOT_1);
        killed.shutdown();

        assertThat(api.get(PLAN, "taskrun", "2026-12-22:8").additionalProperties())
                .containsEntry("phase", "failed")
                .containsEntry("reason", "stuck");
        assertThat(api.get(PLAN, "task", "2026-12-22:7").additionalProperties())
                .containsEntry("status", "unstarted")
                .doesNotContainKey("workspace");
        assertThat(api.exists("lease", "2026-12-22:7")).isFalse();
    }

    @Test
    void restartLeavesATaskBoundElsewhereSince() throws InterruptedException {
        restartAfterAKill("host1/pool-a/slot-9");

        assertThat(api.get(PLAN, "task", "2026-12-22:7").additionalProperties())
                .containsEntry("status", "started")
                .containsEntry("workspace", "host1/pool-a/slot-9");
        assertThat(api.exists("lease", "2026-12-22:7")).isTrue();
        assertThat(api.get(PLAN, "taskrun", "2026-12-22:8").additionalProperties())
                .containsEntry("phase", "failed");
    }

    @Test
    void rejectsTooShortTtlAndTooManySlots() {
        assertThatThrownBy(() -> new Runner.Config(PLAN, POOL, 1, Path.of("/r"), HOST, Map.of(), Duration.ofSeconds(2)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(
                        () -> new Runner.Config(PLAN, POOL, 65, Path.of("/r"), HOST, Map.of(), Duration.ofSeconds(90)))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void logLinesAreJsonObjectsWithEvent() {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        RunnerLog log =
                new RunnerLog(new PrintStream(out, true, StandardCharsets.UTF_8), Clock.fixed(NOW, ZoneOffset.UTC));

        log.warn("sample", "count", 3, "name", "x");

        ObjectNode line = (ObjectNode)
                Json.mapper().readTree(out.toString(StandardCharsets.UTF_8).strip());
        assertThat(line.get("event").asString()).isEqualTo("sample");
        assertThat(line.get("level").asString()).isEqualTo("warn");
        assertThat(line.get("time").asString()).isEqualTo(NOW.toString());
        assertThat(line.get("count").asInt()).isEqualTo(3);
    }

    /**
     * In-memory stand-in for the server: stores resources of one plan, merges patches, enforces the lease holder rule and
     * moves a body {@code labels} object to the system labels, as the server does.
     */
    static class FakeApi implements ApiClient {

        static final String PRINCIPAL = "runner-principal";

        private final Map<String, Resource> store = new ConcurrentHashMap<>();
        private final Map<String, Integer> patchCounts = new ConcurrentHashMap<>();
        private long version;

        private static String key(String type, String id) {
            return type + "/" + id;
        }

        synchronized boolean exists(String type, String id) {
            return store.containsKey(key(type, id));
        }

        synchronized void remove(String type, String id) {
            store.remove(key(type, id));
        }

        synchronized int patches(String type, String id) {
            return patchCounts.getOrDefault(key(type, id), 0);
        }

        synchronized void setHolder(String type, String id, String holder) {
            Map<String, Object> fields =
                    new LinkedHashMap<>(store.get(key(type, id)).additionalProperties());
            fields.put("holder", holder);
            store.put(key(type, id), resource(type, id, fields, null));
        }

        synchronized void putLease(String id, String holder) {
            Map<String, Object> fields = new LinkedHashMap<>();
            fields.put("resourceType", "workspace");
            fields.put("holder", holder);
            fields.put("ttl", "PT1M30S");
            store.put(key("lease", id), resource("lease", id, fields, null));
        }

        synchronized void putWorkspace(String id, String host) {
            Map<String, Object> fields = new LinkedHashMap<>();
            fields.put("host", host);
            store.put(key("workspace", id), resource("workspace", id, fields, null));
        }

        synchronized void putWorkspacePhase(String id, String phase) {
            Map<String, Object> fields = new LinkedHashMap<>();
            fields.put("phase", phase);
            store.put(key("workspace", id), resource("workspace", id, fields, null));
        }

        synchronized void putWorkspaceWithFinalizer(String id, String phase) {
            Map<String, Object> fields = new LinkedHashMap<>();
            fields.put("phase", phase);
            List<String> finalizers = List.of("runner.taskplan/cleanup");
            store.put(key("workspace", id), resource("workspace", id, fields, null, finalizers, null));
        }

        synchronized void putPool(String id) {
            Map<String, Object> template = new LinkedHashMap<>();
            template.put("repository", "git@example.org:repo.git");
            template.put("baseRef", "main");
            template.put("labels", Map.of("team", "core"));
            Map<String, Object> fields = new LinkedHashMap<>();
            fields.put("template", template);
            fields.put("min", 0);
            fields.put("max", 2);
            store.put(key("workspace-pool", id), resource("workspace-pool", id, fields, null));
        }

        synchronized void setPoolField(String id, String name, Object value) {
            Resource pool = store.get(key("workspace-pool", id));
            Map<String, Object> fields = new LinkedHashMap<>(pool.additionalProperties());
            fields.put(name, value);
            store.put(key("workspace-pool", id), resource("workspace-pool", id, fields, null));
        }

        synchronized void setTemplate(String id, String name, Object value) {
            Map<String, Object> template = new LinkedHashMap<>();
            ((Map<?, ?>) store.get(key("workspace-pool", id))
                            .additionalProperties()
                            .get("template"))
                    .forEach((k, v) -> template.put(String.valueOf(k), v));
            template.put(name, value);
            setPoolField(id, "template", template);
        }

        synchronized void removePool() {
            store.remove(key("workspace-pool", POOL));
        }

        synchronized void putTask(String id, String workspace) {
            Map<String, Object> fields = new LinkedHashMap<>();
            fields.put("workspace", workspace);
            store.put(key("task", id), resource("task", id, fields, null));
        }

        @Override
        public synchronized Resource get(String plan, String type, String id) {
            refuseInterrupted();
            Resource found = store.get(key(type, id));
            if (found == null) {
                throw new ApiException(404, "not found", "");
            }
            return found;
        }

        @Override
        public synchronized ListPage list(ListOptions options) {
            refuseInterrupted();
            List<Resource> items = new ArrayList<>();
            String[] field = options.fieldSelector() == null
                    ? null
                    : options.fieldSelector().split("=", 2);
            for (Resource resource : store.values()) {
                if (!resource.type().equals(options.type())) {
                    continue;
                }
                if (field == null
                        || field[1].equals(resource.additionalProperties().get(field[0]))) {
                    items.add(resource);
                }
            }
            return new ListPage(items, version, null);
        }

        @Override
        public synchronized Resource create(String plan, String type, ObjectNode body) {
            refuseInterrupted();
            // Types with day ids come without one.
            String id = body.has("id") ? body.get("id").asString() : "2026-12-22:" + (100 + version);
            if (store.containsKey(key(type, id))) {
                throw new ApiException(409, "exists", "");
            }
            Map<String, Object> fields = fields(body);
            fields.remove("id");
            Map<String, String> labels = labels(fields.remove("labels"));
            List<String> finalizers = finalizers(fields.remove("finalizers"));
            if (type.equals("lease")) {
                fields.put("holder", PRINCIPAL);
            }
            Resource created = resource(type, id, fields, labels, finalizers, null);
            store.put(key(type, id), created);
            return created;
        }

        @Override
        public synchronized Resource patch(
                String plan, String type, String id, ObjectNode patch, Long expectedVersion) {
            refuseInterrupted();
            Resource current = get(plan, type, id);
            if (expectedVersion != null && expectedVersion != current.version()) {
                throw new ApiException(409, "version conflict", "");
            }
            if (type.equals("lease")
                    && !PRINCIPAL.equals(current.additionalProperties().get("holder"))) {
                throw new ApiException(409, "not the holder", "");
            }
            if (patch.has("finalizers") && expectedVersion == null) {
                throw new ApiException(422, "a change to finalizers needs the expected version", "");
            }
            Map<String, Object> fields = new LinkedHashMap<>(current.additionalProperties());
            fields.putAll(fields(patch));
            Map<String, String> labels = current.labels();
            Object added = fields.remove("labels");
            if (added != null) {
                labels = new LinkedHashMap<>(labels == null ? Map.of() : labels);
                labels.putAll(labels(added));
            }
            Object names = fields.remove("finalizers");
            List<String> finalizers = patch.has("finalizers") ? finalizers(names) : current.finalizers();
            fields.values().removeIf(Objects::isNull);
            patchCounts.merge(key(type, id), 1, Integer::sum);
            Resource updated = resource(type, id, fields, labels, finalizers, current.deletionTime());
            if (current.deletionTime() != null && finalizers == null) {
                store.remove(key(type, id));
            } else {
                store.put(key(type, id), updated);
            }
            return updated;
        }

        @Override
        public synchronized Resource delete(String plan, String type, String id, Long expectedVersion) {
            Resource current = get(plan, type, id);
            if (current.finalizers() == null) {
                store.remove(key(type, id));
                return current;
            }
            Resource deleting =
                    resource(type, id, current.additionalProperties(), current.labels(), current.finalizers(), NOW);
            store.put(key(type, id), deleting);
            return deleting;
        }

        /** As the HTTP client, which sends nothing from an interrupted thread. */
        private static void refuseInterrupted() {
            if (Thread.currentThread().isInterrupted()) {
                throw new UncheckedIOException(new InterruptedIOException("interrupted"));
            }
        }

        @Override
        public ApiWatch watch(WatchOptions options) {
            return new ApiWatch() {
                @Override
                public WatchItem next(Duration idle) throws InterruptedException {
                    Thread.sleep(idle.toMillis());
                    return new WatchItem.Idle();
                }

                @Override
                public void close() {}
            };
        }

        private Resource resource(String type, String id, Map<String, Object> fields, Map<String, String> labels) {
            return resource(type, id, fields, labels, null, null);
        }

        private Resource resource(
                String type,
                String id,
                Map<String, Object> fields,
                Map<String, String> labels,
                List<String> finalizers,
                Instant deletionTime) {
            return new Resource(
                    type,
                    PLAN,
                    id,
                    ++version,
                    null,
                    null,
                    null,
                    null,
                    labels,
                    null,
                    null,
                    finalizers,
                    deletionTime,
                    fields);
        }

        /** The finalizers of a request body; null when there are none. */
        private static List<String> finalizers(Object raw) {
            if (!(raw instanceof List<?> names) || names.isEmpty()) {
                return null;
            }
            return names.stream().map(String::valueOf).toList();
        }

        private static Map<String, Object> fields(ObjectNode node) {
            Map<String, Object> out = new LinkedHashMap<>();
            node.properties().forEach(e -> out.put(e.getKey(), Json.mapper().convertValue(e.getValue(), Object.class)));
            return out;
        }

        private static Map<String, String> labels(Object raw) {
            Map<String, String> out = new LinkedHashMap<>();
            if (raw != null) {
                Json.mapper()
                        .valueToTree(raw)
                        .properties()
                        .forEach(e -> out.put(e.getKey(), e.getValue().asString()));
            }
            return out;
        }
    }
}
