package org.taskplan.cli.runner;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;
import org.taskplan.cli.runner.ShellExecutor.Outcome;
import org.taskplan.cli.runner.ShellExecutor.Result;
import org.taskplan.cli.runner.ShellExecutor.RunContext;
import org.taskplan.cli.trace.TraceContext;

@DisabledOnOs(OS.WINDOWS)
@Timeout(60)
class ShellExecutorTest {

    private static final RunContext CONTEXT =
            new RunContext("2026-12-22:1", "proj/sub", "http://localhost:8080", "secret-tok", "2026-12-22:7");
    private static final Duration LONG = Duration.ofSeconds(30);

    @TempDir
    Path dir;

    private final ByteArrayOutputStream out = new ByteArrayOutputStream();
    private final ShellExecutor executor = new ShellExecutor(ShellExecutor.DEFAULT_MAX_OUTPUT, Duration.ofMillis(500));

    private Result run(String command, Duration timeout) throws InterruptedException {
        return executor.start(command, dir, CONTEXT, timeout, out).await();
    }

    @Test
    void propagatesExitCodesAndCapturesBothStreamsInTheSlotDirectory() throws Exception {
        Result result = run("pwd; echo oops >&2; exit 7", LONG);

        assertThat(result.exitCode()).isEqualTo(7);
        assertThat(result.outcome()).isEqualTo(Outcome.EXITED);
        assertThat(result.truncated()).isFalse();
        assertThat(out.toString()).contains(dir.toRealPath().toString(), "oops");
        assertThat(result.tail()).contains("oops");
        assertThat(run("true", LONG).exitCode()).isZero();
        assertThat(run("kill -KILL $$", LONG).exitCode()).isEqualTo(137);
    }

    @Test
    void exportsTheRunContext() throws Exception {
        run("echo \"$TASKPLAN_TASK|$TASKPLAN_PLAN|$TASKPLAN_URL|$TASKPLAN_TOKEN|$TASKPLAN_RUN\"", LONG);

        assertThat(out.toString()).contains("2026-12-22:1|proj/sub|http://localhost:8080|secret-tok|2026-12-22:7");
    }

    @Test
    void dropsTheRunnersOwnTaskplanVariables() {
        Map<String, String> env = new HashMap<>(Map.of("TASKPLAN_TOKEN", "runner", "TASKPLAN_AGENT", "a", "PATH", "p"));

        ShellExecutor.environment(env, new RunContext("t", "p", "u", null, "r"));

        assertThat(env).containsOnlyKeys("PATH", "TASKPLAN_TASK", "TASKPLAN_PLAN", "TASKPLAN_URL", "TASKPLAN_RUN");
        assertThat(CONTEXT.toString()).doesNotContain("secret-tok");
    }

    @Test
    void passesTheTaskrunTraceAsTraceparent() {
        Map<String, String> env =
                new HashMap<>(Map.of("TRACEPARENT", "00-" + "1".repeat(32) + "-" + "2".repeat(16) + "-01"));
        TraceContext trace = TraceContext.parse("00-" + "a".repeat(32) + "-" + "b".repeat(16) + "-01");

        ShellExecutor.environment(env, new RunContext("t", "p", "u", null, "r", trace));

        // The runner's own parent context is replaced by the taskrun's: the command joins the run's trace.
        assertThat(env).containsEntry("TRACEPARENT", "00-" + "a".repeat(32) + "-" + "b".repeat(16) + "-01");
    }

    @Test
    void untracedRunDoesNotInheritTheRunnersTraceparent() {
        Map<String, String> env =
                new HashMap<>(Map.of("TRACEPARENT", "00-" + "1".repeat(32) + "-" + "2".repeat(16) + "-01"));

        ShellExecutor.environment(env, new RunContext("t", "p", "u", null, "r"));

        assertThat(env).doesNotContainKey("TRACEPARENT");
    }

    @Test
    void timeoutKillsTheWholeProcessGroup() throws Exception {
        // The child ignores SIGTERM, so only the SIGKILL of the group ends it.
        Result result = run("bash -c 'trap \"\" TERM; echo $$ > child; sleep 60' & wait", Duration.ofSeconds(3));

        assertThat(result.outcome()).isEqualTo(Outcome.TIMEOUT);
        assertThat(result.exitCode()).isNotZero();
        assertGone(dir.resolve("child"));
    }

    @Test
    void cancelKillsTheWholeProcessGroup() throws Exception {
        ShellExecutor.Execution execution = executor.start("sleep 60 & echo $! > child; wait", dir, CONTEXT, LONG, out);
        Path child = dir.resolve("child");
        while (!Files.exists(child) || Files.readString(child).isBlank()) {
            Thread.sleep(20);
        }

        execution.cancel();

        assertThat(execution.await().outcome()).isEqualTo(Outcome.CANCELED);
        assertGone(child);
    }

    @Test
    void killsWhatTheShellLeftBehind() throws Exception {
        Result result = run("sleep 60 & echo $! > child", LONG);

        assertThat(result.exitCode()).isZero();
        assertThat(result.outcome()).isEqualTo(Outcome.EXITED);
        assertGone(dir.resolve("child"));
    }

    @Test
    void capsTheCapturedOutput() throws Exception {
        Result result = new ShellExecutor(10, Duration.ZERO)
                .start("head -c 1000000 /dev/zero | tr '\\0' x; echo END; exit 3", dir, CONTEXT, LONG, out)
                .await();

        assertThat(result.exitCode()).isEqualTo(3);
        assertThat(result.truncated()).isTrue();
        // A login profile may print before the command, so only the end and the size are certain.
        assertThat(out.toString()).endsWith("\n" + ShellExecutor.TRUNCATION_MARKER + "\n");
        assertThat(out.size()).isLessThanOrEqualTo(10 + ShellExecutor.TRUNCATION_MARKER.length() + 2);
        assertThat(result.tail()).hasSize(ShellExecutor.TAIL_BYTES).endsWith("END\n");
    }

    @Test
    void aFailingSinkDoesNotBlockTheCommand() throws Exception {
        OutputStream broken = new OutputStream() {
            @Override
            public void write(int b) throws IOException {
                throw new IOException("upload failed");
            }
        };

        Result result = executor.start("head -c 1000000 /dev/zero", dir, CONTEXT, LONG, broken)
                .await();

        assertThat(result.exitCode()).isZero();
        assertThat(result.outputError()).isEqualTo("upload failed");
    }

    @Test
    void timeoutComesFromTheTaskThenThePool() {
        assertThat(ShellExecutor.timeout("PT5M", "PT2H")).isEqualTo(Duration.ofMinutes(5));
        assertThat(ShellExecutor.timeout(null, "P1DT2H")).isEqualTo(Duration.ofHours(26));
        assertThat(ShellExecutor.timeout(null, "P1W")).isEqualTo(Duration.ofDays(7));
        assertThat(ShellExecutor.timeout(null, null)).isEqualTo(Duration.ofHours(1));
    }

    private static void assertGone(Path pidFile) throws Exception {
        long pid = Long.parseLong(Files.readString(pidFile).strip());
        // A killed orphan stays a zombie until it is reaped, which counts as gone.
        Path stat = Path.of("/proc", Long.toString(pid), "stat");
        for (int i = 0; i < 100; i++) {
            boolean alive = ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false)
                    && !(Files.exists(stat) && Files.readString(stat).contains(") Z "));
            if (!alive) {
                return;
            }
            Thread.sleep(50);
        }
        throw new AssertionError("process " + pid + " is still alive");
    }
}
