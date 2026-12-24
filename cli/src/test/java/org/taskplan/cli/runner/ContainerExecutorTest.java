package org.taskplan.cli.runner;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;
import org.taskplan.cli.runner.ContainerExecutor.Network;
import org.taskplan.cli.runner.ContainerExecutor.Options;
import org.taskplan.cli.runner.ShellExecutor.Outcome;
import org.taskplan.cli.runner.ShellExecutor.Result;
import org.taskplan.cli.runner.ShellExecutor.RunContext;

@DisabledOnOs(OS.WINDOWS)
@Timeout(300)
class ContainerExecutorTest {

    private static final String IMAGE = "alpine";
    private static final Duration LONG = Duration.ofMinutes(4);

    /** The engine that can run containers here, or null: a CLI on the PATH that answers {@code info}. */
    private static String engine;

    @BeforeAll
    static void findEngine() throws Exception {
        engine = ContainerExecutor.detectEngine()
                .filter(ContainerExecutorTest::usable)
                .orElse(null);
    }

    private static boolean usable(String engine) {
        try {
            Process process = new ProcessBuilder(engine, "info")
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                    .redirectError(ProcessBuilder.Redirect.DISCARD)
                    .start();
            return process.waitFor(60, TimeUnit.SECONDS) && process.exitValue() == 0;
        } catch (IOException e) {
            return false;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    @TempDir
    Path dir;

    private static final RunContext CONTEXT =
            new RunContext("2026-12-22:1", "proj/sub", "http://localhost:8080", "secret-tok", "2026-12-22:7");

    // Unit tests: they need no engine.

    @Test
    void buildsTheEngineCommandLine() {
        Path slot = Path.of("/var/lib/taskplan/slot-1");

        List<String> argv = ContainerExecutor.argv(
                "podman",
                "taskplan-2026-12-22-7",
                "alpine:3.20   ls  -l /workspace",
                true,
                new Options(Network.NONE, "2", "512m"),
                slot,
                CONTEXT);

        assertThat(argv)
                .containsExactly(
                        "podman",
                        "run",
                        "--rm",
                        "--name",
                        "taskplan-2026-12-22-7",
                        "--network",
                        "none",
                        "--cpus",
                        "2",
                        "--memory",
                        "512m",
                        "-v",
                        "/var/lib/taskplan/slot-1:/workspace:ro",
                        "-w",
                        "/workspace",
                        "-e",
                        "TASKPLAN_TASK",
                        "-e",
                        "TASKPLAN_PLAN",
                        "-e",
                        "TASKPLAN_URL",
                        "-e",
                        "TASKPLAN_RUN",
                        "-e",
                        "TASKPLAN_TOKEN",
                        "alpine:3.20",
                        "ls",
                        "-l",
                        "/workspace");
        assertThat(argv).doesNotContain("secret-tok");
    }

    @Test
    void readWriteRunsMountTheSlotWithoutReadOnly() {
        List<String> argv = ContainerExecutor.argv(
                "docker",
                "n",
                "alpine true",
                false,
                new Options(Network.BRIDGE, null, null),
                Path.of("/slot"),
                new RunContext("t", "p", "u", null, "r"));

        assertThat(argv).contains("/slot:/workspace").doesNotContain("/slot:/workspace:ro");
        assertThat(argv).containsSequence("--network", "bridge").doesNotContain("--cpus", "--memory", "TASKPLAN_TOKEN");
    }

    @Test
    void rejectsAnEmptyCommandAndAPathItCannotMount() {
        assertThatThrownBy(() ->
                        ContainerExecutor.argv("docker", "n", "  ", true, Options.DEFAULT, Path.of("/slot"), CONTEXT))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ContainerExecutor.argv(
                        "docker", "n", "alpine", true, Options.DEFAULT, Path.of("/a:b"), CONTEXT))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void rejectsAnImageThatTheEngineWouldReadAsAnOption() {
        for (String command : List.of("--privileged alpine true", "-v=/:/host alpine true")) {
            assertThatThrownBy(() -> ContainerExecutor.argv(
                            "docker", "n", command, true, Options.DEFAULT, Path.of("/slot"), CONTEXT))
                    .isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test
    void rejectsInvalidLimits() {
        assertThatThrownBy(() -> new Options(Network.NONE, "two", null)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new Options(Network.NONE, null, "1 GB")).isInstanceOf(IllegalArgumentException.class);
        assertThat(new Options(Network.NONE, "0.5", "1g")).isNotNull();
    }

    @Test
    void containerNamesAreValid() {
        assertThat(ContainerExecutor.containerName("2026-12-22:7")).isEqualTo("taskplan-2026-12-22-7");
    }

    @Test
    void detectsTheEngineOnThePath() throws IOException {
        Path bin = Files.createDirectories(dir.resolve("bin"));
        Path podman = Files.createFile(bin.resolve("podman"));
        assertThat(podman.toFile().setExecutable(true)).isTrue();

        assertThat(ContainerExecutor.detectEngine("/nonexistent:" + bin)).contains("podman");
        assertThat(ContainerExecutor.detectEngine("/nonexistent")).isEmpty();
        assertThat(ContainerExecutor.detectEngine(null)).isEqualTo(Optional.empty());
    }

    // Engine tests: skipped when no usable Docker or Podman is on this host.

    private Result run(String command, boolean readOnly, ByteArrayOutputStream out) throws InterruptedException {
        ContainerExecutor executor = new ContainerExecutor(engine, new ShellExecutor());
        return executor.start(command, readOnly, Options.DEFAULT, dir, runContext(), LONG, out)
                .await();
    }

    private static RunContext runContext() {
        return new RunContext("t", "p", "http://localhost:8080", "secret-tok", "it-" + UUID.randomUUID());
    }

    @Test
    void runsTheImageInTheSlotAndPropagatesTheExitCode() throws Exception {
        assumeTrue(engine != null, "no usable docker or podman");
        Files.writeString(dir.resolve("marker"), "x");
        ByteArrayOutputStream out = new ByteArrayOutputStream();

        // The command is split on white space, so no quoting: list the slot, then fail with a known exit code.
        Result listed = run(IMAGE + " ls /workspace/marker", true, out);
        Result failed = run(IMAGE + " ls /workspace/missing", true, out);

        assertThat(listed.exitCode()).isZero();
        assertThat(out.toString()).contains("/workspace/marker");
        assertThat(failed.exitCode()).isNotZero();
        assertThat(failed.outcome()).isEqualTo(Outcome.EXITED);
    }

    @Test
    void exportsTheRunContext() throws Exception {
        assumeTrue(engine != null, "no usable docker or podman");
        ByteArrayOutputStream out = new ByteArrayOutputStream();

        Result result = run(IMAGE + " printenv TASKPLAN_TASK", true, out);

        assertThat(result.exitCode()).isZero();
        assertThat(out.toString().strip()).isEqualTo("t");
    }

    @Test
    void readOnlyMountPreventsWrites() throws Exception {
        assumeTrue(engine != null, "no usable docker or podman");
        ByteArrayOutputStream out = new ByteArrayOutputStream();

        Result result = run(IMAGE + " touch /workspace/written", true, out);

        assertThat(result.exitCode()).isNotZero();
        assertThat(dir.resolve("written")).doesNotExist();
    }

    @Test
    void readWriteMountReachesTheSlot() throws Exception {
        assumeTrue(engine != null, "no usable docker or podman");
        ByteArrayOutputStream out = new ByteArrayOutputStream();

        Result result = run(IMAGE + " touch /workspace/written", false, out);

        assertThat(result.exitCode()).isZero();
        assertThat(dir.resolve("written")).exists();
    }

    @Test
    void removesTheContainerAfterTheRun() throws Exception {
        assumeTrue(engine != null, "no usable docker or podman");
        RunContext context = runContext();
        String name = ContainerExecutor.containerName(context.run());
        ContainerExecutor executor = new ContainerExecutor(engine, new ShellExecutor());

        executor.start(IMAGE + " true", true, Options.DEFAULT, dir, context, LONG, new ByteArrayOutputStream())
                .await();

        assertThat(exitCode(engine, "container", "inspect", name)).isNotZero();
    }

    private static int exitCode(String... argv) throws InterruptedException {
        try {
            Process process = new ProcessBuilder(argv)
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                    .redirectError(ProcessBuilder.Redirect.DISCARD)
                    .start();
            process.waitFor(60, TimeUnit.SECONDS);
            return process.exitValue();
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }
}
