package org.taskplan.cli.runner;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Period;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;
import org.taskplan.cli.trace.TraceContext;

/**
 * The {@code shell} executor (PRD-technical.md, Runner): {@code bash -lc <command>} in the slot directory, in its own
 * process group, with a timeout.
 *
 * <p>The process group is killed ({@code SIGTERM}, then {@code SIGKILL} after the grace period) on timeout and on
 * {@link Execution#cancel}. When the shell itself has exited, whatever it left running in the group is killed too, so
 * nothing outlives the run in the slot. A process that moves to another session ({@code setsid}) escapes; the
 * {@code container} executor is the answer to that. What a killed runner leaves running is ended by the next one, which
 * finds it by {@code TASKPLAN_SLOT}, the directory the command started in ({@link SlotProcesses}). POSIX only: needs
 * {@code setsid} or, failing that, {@code perl}.
 *
 * <p>Because the command runs in its own session, signals sent to the runner's terminal do not reach it: the owner of an
 * {@link Execution} must cancel it when the runner stops.
 *
 * <p>stdin is empty. stdout and stderr are merged and streamed to the given sink as they arrive, up to {@code maxOutput}
 * bytes; past the cap a final {@link #TRUNCATION_MARKER} line is written and the rest is read and dropped. The command
 * inherits the runner's environment except its {@code TASKPLAN_*} variables, which are replaced by those of the run.
 *
 * <p>Thread safe.
 */
public final class ShellExecutor {

    /** The default output cap, the default of {@code taskplan.artifact.maxSize} (PRD.md, Artifact). */
    public static final long DEFAULT_MAX_OUTPUT = 64L * 1024 * 1024;

    /** The default run timeout, the default of a pool's {@code runTimeout}. */
    public static final Duration DEFAULT_TIMEOUT = Duration.ofHours(1);

    /** The line ending a capped output. */
    public static final String TRUNCATION_MARKER = "[taskplan: output cut at the size cap]";

    /** How many of the last output bytes are kept in {@link Result#tail}. */
    static final int TAIL_BYTES = 4096;

    /** How long the output is still read after the process group was killed. */
    private static final Duration DRAIN = Duration.ofSeconds(5);

    /**
     * The identity of a run, exported to the command.
     *
     * @param task {@code TASKPLAN_TASK}, the task id
     * @param plan {@code TASKPLAN_PLAN}
     * @param url {@code TASKPLAN_URL}, the server URL
     * @param token {@code TASKPLAN_TOKEN}, or null when the server needs none; see {@link RunTokens}
     * @param run {@code TASKPLAN_RUN}, the taskrun id
     * @param trace the trace context of the taskrun, passed to the command as {@code TRACEPARENT}; null when not traced
     */
    public record RunContext(String task, String plan, String url, String token, String run, TraceContext trace) {

        public RunContext {
            Objects.requireNonNull(task, "task");
            Objects.requireNonNull(plan, "plan");
            Objects.requireNonNull(url, "url");
            Objects.requireNonNull(run, "run");
        }

        /** A run without trace context. */
        public RunContext(String task, String plan, String url, String token, String run) {
            this(task, plan, url, token, run, null);
        }

        /** Leaves the token out, so it cannot end up in a log. */
        @Override
        public String toString() {
            return "RunContext[task=" + task + ", plan=" + plan + ", url=" + url + ", run=" + run + "]";
        }
    }

    /** Why a run ended. */
    public enum Outcome {
        /** The command ended by itself. */
        EXITED,
        /** The timeout expired and the group was killed. */
        TIMEOUT,
        /** {@link Execution#cancel} killed the group. */
        CANCELED
    }

    /**
     * The result of a run.
     *
     * @param exitCode the exit code of the shell; 128 + signal number when a signal ended it
     * @param outcome why it ended
     * @param truncated whether output past the cap was dropped
     * @param tail the last bytes of the output as text, capped or not (for {@code outputSummary})
     * @param outputError why the sink failed, or null; the sink then got only part of the output
     * @param bytes how many bytes the command wrote to the sink's stream, the dropped ones included
     * @param errorBytes the same for stderr when it has its own sink, else 0
     * @param errorTruncated whether stderr past the cap was dropped, when it has its own sink
     */
    public record Result(
            int exitCode,
            Outcome outcome,
            boolean truncated,
            String tail,
            String outputError,
            long bytes,
            long errorBytes,
            boolean errorTruncated) {}

    private final long maxOutput;
    private final Duration grace;

    public ShellExecutor() {
        this(DEFAULT_MAX_OUTPUT, Duration.ofSeconds(10));
    }

    /**
     * @param maxOutput the most output bytes written to a sink, not counting the truncation marker
     * @param grace the time between {@code SIGTERM} and {@code SIGKILL}
     */
    public ShellExecutor(long maxOutput, Duration grace) {
        if (maxOutput < 0) {
            throw new IllegalArgumentException("maxOutput must not be negative");
        }
        this.maxOutput = maxOutput;
        this.grace = Objects.requireNonNull(grace, "grace");
    }

    /**
     * The timeout of a run: the task's {@code timeout}, else the pool's {@code runTimeout}, else {@link #DEFAULT_TIMEOUT}
     * (both ISO 8601, either may be null). A year counts 365 days and a month 30.
     */
    public static Duration timeout(String taskTimeout, String poolRunTimeout) {
        String value = taskTimeout != null ? taskTimeout : poolRunTimeout;
        if (value == null) {
            return DEFAULT_TIMEOUT;
        }
        int t = value.indexOf('T');
        String date = t < 0 ? value : value.substring(0, t);
        Duration time = t < 0 ? Duration.ZERO : Duration.parse("P" + value.substring(t));
        if (date.equals("P")) {
            return time;
        }
        Period period = Period.parse(date);
        return time.plusDays(period.getYears() * 365L + period.getMonths() * 30L + period.getDays());
    }

    /**
     * Starts {@code command} in {@code dir}. The sink is written from another thread and is flushed, not closed.
     *
     * @throws UncheckedIOException when the process cannot be started
     */
    public Execution start(String command, Path dir, RunContext context, Duration timeout, OutputStream sink) {
        Objects.requireNonNull(command, "command");
        Objects.requireNonNull(dir, "dir");
        Objects.requireNonNull(context, "context");
        Objects.requireNonNull(timeout, "timeout");
        Objects.requireNonNull(sink, "sink");
        return start(
                List.of("bash", "-lc", command),
                dir,
                env -> environment(env, context),
                new byte[0],
                timeout,
                sink,
                null);
    }

    /**
     * Starts {@code argv} without a shell, under the same process group, timeout and output cap rules.
     *
     * @param env edits the environment inherited from the runner
     * @param stdin the bytes written to the standard input of the command
     * @param errorSink the sink of stderr, capped on its own, or null to merge stderr into {@code sink}
     */
    Execution start(
            List<String> argv,
            Path dir,
            Consumer<Map<String, String>> env,
            byte[] stdin,
            Duration timeout,
            OutputStream sink,
            OutputStream errorSink) {
        List<String> command = new ArrayList<>(newSession());
        command.addAll(argv);
        ProcessBuilder builder =
                new ProcessBuilder(command).directory(dir.toFile()).redirectErrorStream(errorSink == null);
        env.accept(builder.environment());
        builder.environment().put(SlotProcesses.ENV, SlotProcesses.mark(dir));
        Process process;
        try {
            process = builder.start();
        } catch (IOException e) {
            throw new UncheckedIOException("cannot start the command in " + dir, e);
        }
        // From its own thread: a command that does not read its input must not block the caller.
        Thread.ofVirtual().name("run-input").start(() -> {
            try (OutputStream in = process.getOutputStream()) {
                in.write(stdin);
            } catch (IOException e) {
                // The command ended, or closed its input, without reading all of it.
            }
        });
        Capture errors = errorSink == null ? null : new Capture(errorSink, maxOutput);
        Execution execution = new Execution(process, new Capture(sink, maxOutput), errors);
        execution.supervise(timeout);
        return execution;
    }

    /** Replaces every {@code TASKPLAN_*} variable of {@code env} by those of the run. */
    static void environment(Map<String, String> env, RunContext context) {
        env.keySet().removeIf(name -> name.startsWith("TASKPLAN_"));
        env.put("TASKPLAN_TASK", context.task());
        env.put("TASKPLAN_PLAN", context.plan());
        env.put("TASKPLAN_URL", context.url());
        env.put("TASKPLAN_RUN", context.run());
        if (context.token() != null) {
            env.put("TASKPLAN_TOKEN", context.token());
        }
        // The command runs in the taskrun's span: its own requests to the API join the trace of the run.
        env.remove(TraceContext.ENV);
        if (context.trace() != null) {
            env.put(TraceContext.ENV, context.trace().toHeader());
        }
    }

    /**
     * The command prefix that makes the child the leader of a new session and process group, so its pid is the group id.
     * Both forms exec in place: a child of this JVM is not a group leader yet, so {@code setsid} does not fork.
     */
    private static List<String> newSession() {
        String path = Objects.requireNonNullElse(System.getenv("PATH"), "/usr/bin:/bin");
        for (String dir : path.split(":")) {
            if (Files.isExecutable(Path.of(dir, "setsid"))) {
                return List.of("setsid");
            }
        }
        return List.of("perl", "-MPOSIX", "-e", "POSIX::setsid(); exec @ARGV or die", "--");
    }

    /** Signals every process of the group; a group that is already empty is not an error. */
    private static void signalGroup(long group, String signal) {
        try {
            new ProcessBuilder("bash", "-c", "kill -s \"$1\" -- \"-$2\"", "kill", signal, Long.toString(group))
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                    .redirectError(ProcessBuilder.Redirect.DISCARD)
                    .start()
                    .onExit()
                    .join();
        } catch (IOException e) {
            throw new UncheckedIOException("cannot signal process group " + group, e);
        }
    }

    /** A started command. */
    public final class Execution {

        private final Process process;
        private final Capture capture;
        private final Capture errors;
        private final CompletableFuture<Result> result = new CompletableFuture<>();
        private final CompletableFuture<Void> cancelRequest = new CompletableFuture<>();

        private Execution(Process process, Capture capture, Capture errors) {
            this.process = process;
            this.capture = capture;
            this.errors = errors;
        }

        /** Kills the process group. Returns at once; {@link #await} reports the end. Safe from any thread. */
        public void cancel() {
            cancelRequest.complete(null);
        }

        /**
         * Waits for the run to end.
         *
         * @throws InterruptedException when the waiting thread is interrupted; the run is then canceled
         */
        public Result await() throws InterruptedException {
            try {
                return result.get();
            } catch (InterruptedException e) {
                cancel();
                throw e;
            } catch (ExecutionException e) {
                throw new IllegalStateException("the run could not be supervised", e.getCause());
            }
        }

        private void supervise(Duration timeout) {
            Thread pump = Thread.ofVirtual().name("run-output").start(() -> capture.drain(process.getInputStream()));
            Thread errorPump = errors == null
                    ? null
                    : Thread.ofVirtual().name("run-errors").start(() -> errors.drain(process.getErrorStream()));
            Thread.ofVirtual().name("run-supervisor").start(() -> {
                try {
                    result.complete(end(timeout, pump, errorPump));
                } catch (InterruptedException | ExecutionException | RuntimeException e) {
                    process.destroyForcibly();
                    result.completeExceptionally(e);
                }
            });
        }

        private Result end(Duration timeout, Thread pump, Thread errorPump)
                throws InterruptedException, ExecutionException {
            long group = process.pid();
            Outcome outcome = Outcome.EXITED;
            try {
                CompletableFuture.anyOf(process.onExit(), cancelRequest)
                        .get(TimeUnit.NANOSECONDS.convert(timeout), TimeUnit.NANOSECONDS);
                if (process.isAlive()) {
                    outcome = Outcome.CANCELED;
                }
            } catch (TimeoutException e) {
                outcome = Outcome.TIMEOUT;
            }
            if (outcome != Outcome.EXITED) {
                signalGroup(group, "TERM");
                // The whole group gets the grace period, not only the shell: the output closes when all have ended.
                long deadline = System.nanoTime() + grace.toNanos();
                process.waitFor(grace);
                pump.join(Duration.ofNanos(Math.max(0, deadline - System.nanoTime())));
            }
            signalGroup(group, "KILL");
            int exitCode = process.waitFor();
            // A process that escaped the group may hold the output open: stop listening to it.
            pump.join(DRAIN);
            Result failures = null;
            if (errors != null) {
                errorPump.join(DRAIN);
                failures = errors.close(exitCode, outcome);
            }
            Result output = capture.close(exitCode, outcome);
            return failures == null
                    ? output
                    : new Result(
                            exitCode,
                            outcome,
                            output.truncated(),
                            output.tail(),
                            output.outputError(),
                            output.bytes(),
                            failures.bytes(),
                            failures.truncated());
        }
    }

    /** Copies the output to the sink up to the cap and keeps its tail. */
    private static final class Capture {

        private final OutputStream sink;
        private final byte[] tail = new byte[TAIL_BYTES];
        private long remaining;
        private long total;
        private int lastWritten = '\n';
        private boolean truncated;
        private boolean closed;
        private String error;

        Capture(OutputStream sink, long maxOutput) {
            this.sink = sink;
            this.remaining = maxOutput;
        }

        void drain(InputStream in) {
            byte[] buffer = new byte[8192];
            try {
                for (int n = in.read(buffer); n >= 0; n = in.read(buffer)) {
                    accept(buffer, n);
                }
            } catch (IOException e) {
                fail(e);
            }
        }

        private synchronized void accept(byte[] buffer, int length) {
            if (closed) {
                return;
            }
            for (int i = 0; i < length; i++) {
                tail[(int) (total++ % TAIL_BYTES)] = buffer[i];
            }
            if (truncated) {
                return;
            }
            int kept = (int) Math.min(length, remaining);
            remaining -= kept;
            truncated = kept < length;
            if (error != null) {
                return;
            }
            try {
                sink.write(buffer, 0, kept);
                if (kept > 0) {
                    lastWritten = buffer[kept - 1];
                }
                if (truncated) {
                    String marker = (lastWritten == '\n' ? "" : "\n") + TRUNCATION_MARKER + "\n";
                    sink.write(marker.getBytes(StandardCharsets.UTF_8));
                }
                sink.flush();
            } catch (IOException | RuntimeException e) {
                // Keep reading, or the command would block on a full pipe.
                fail(e);
            }
        }

        private synchronized void fail(Exception e) {
            if (error == null) {
                error = String.valueOf(e.getMessage());
            }
        }

        synchronized Result close(int exitCode, Outcome outcome) {
            closed = true;
            int length = (int) Math.min(total, TAIL_BYTES);
            byte[] last = new byte[length];
            for (int i = 0; i < length; i++) {
                last[i] = tail[(int) ((total - length + i) % TAIL_BYTES)];
            }
            String text = new String(last, StandardCharsets.UTF_8);
            return new Result(exitCode, outcome, truncated, text, error, total, 0, false);
        }
    }
}
