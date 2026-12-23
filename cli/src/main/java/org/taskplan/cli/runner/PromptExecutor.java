package org.taskplan.cli.runner;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.stream.Collectors;
import org.taskplan.cli.runner.ShellExecutor.Outcome;
import org.taskplan.cli.runner.ShellExecutor.RunContext;
import org.taskplan.client.Json;

/**
 * The {@code prompt} executor (PRD-technical.md, Runner): runs the task's context commands, composes the prompt and runs
 * a non-interactive agent CLI on it in the slot directory.
 *
 * <p>Context commands follow PRD.md, Privileged task fields: argv only, on the pool's allowlist, in the slot
 * {@link Sandbox}, with a scrubbed environment, a timeout each and for the whole phase, and capped output. The first
 * refused or failing command ends the run before the agent starts, unless the pool says to continue.
 *
 * <p>The agent gets the prompt on stdin and the environment of a {@link ShellExecutor} run. The transcript sink receives
 * one {@code taskplan.context} JSON line (the context steps and the SHA-256 of the prompt), then the agent's stdout and
 * stderr.
 *
 * <p>Thread safe. As with {@link ShellExecutor}, the owner of an {@link Execution} must cancel it when the runner stops.
 */
public final class PromptExecutor {

    /**
     * Limits of the context phase.
     *
     * @param commandTimeout per command ({@code taskplan.contextCommands.timeout})
     * @param phaseTimeout for all commands together
     * @param maxOutput bytes of stdout, and of stderr, per command ({@code taskplan.contextCommands.maxOutput})
     */
    public record Limits(Duration commandTimeout, Duration phaseTimeout, long maxOutput) {

        public static final Limits DEFAULT = new Limits(Duration.ofSeconds(60), Duration.ofMinutes(5), 64 * 1024);
    }

    /**
     * What to run.
     *
     * @param preprompt the task's {@code preprompt}, may be null
     * @param spec the task's {@code spec}, may be null
     * @param contextCommands the task's {@code contextCommands}, may be null
     * @param allowlist the pool's {@code contextCommandAllowlist}; null means the default, empty allows none
     * @param config the pool's {@code executorConfig.prompt}
     * @param dir the slot directory
     * @param context the identity of the run
     * @param timeout the run timeout, covering the context phase and the agent; see {@link ShellExecutor#timeout}
     */
    public record Request(
            String preprompt,
            String spec,
            List<String> contextCommands,
            List<String> allowlist,
            PromptConfig config,
            Path dir,
            RunContext context,
            Duration timeout) {

        public Request {
            contextCommands = contextCommands == null ? List.of() : List.copyOf(contextCommands);
            Objects.requireNonNull(config, "config");
            Objects.requireNonNull(dir, "dir");
            Objects.requireNonNull(context, "context");
            Objects.requireNonNull(timeout, "timeout");
        }
    }

    /** How a context step ended. */
    public enum StepStatus {
        OK,
        /** Refused before execution: not an argv line, not on the allowlist, or there is no sandbox. */
        DENIED,
        /** A non-zero exit code, or the command could not be started. */
        FAILED,
        TIMEOUT,
        CANCELED
    }

    /**
     * The audit record of one context command.
     *
     * @param argv empty when the command could not be parsed
     * @param exitCode -1 when nothing was run
     * @param bytes the bytes written to stdout and stderr together
     * @param detail why the command was refused or not started, or null
     */
    public record Step(
            String command,
            List<String> argv,
            StepStatus status,
            Instant startTime,
            Instant endTime,
            int exitCode,
            long bytes,
            boolean truncated,
            String detail) {}

    /**
     * The result of a run, ready to be reported on the taskrun.
     *
     * @param phase {@code succeeded}, {@code failed} or {@code canceled}
     * @param reason the taskrun {@code reason}, or null when succeeded
     * @param message what went wrong, or null
     * @param exitCode the exit code of the agent, or null when it was not started
     * @param outputSummary the agent's final message, or null
     * @param costUsd reported by the agent, else computed from the pool's price table, else null
     * @param steps one per context command reached
     * @param promptSha256 the hash of the composed prompt, or null when the run ended before it
     * @param transcriptError why the transcript sink failed, or null
     */
    public record Result(
            String phase,
            String reason,
            String message,
            Integer exitCode,
            String outputSummary,
            String model,
            Long inputTokens,
            Long outputTokens,
            Double costUsd,
            long durationMs,
            List<Step> steps,
            String promptSha256,
            String transcriptError) {

        /** The merge-patch of the taskrun at the end of the run; unknown values are left out. */
        public Map<String, Object> taskrunPatch() {
            Map<String, Object> patch = new LinkedHashMap<>();
            patch.put("phase", phase);
            put(patch, "reason", reason);
            put(patch, "exitCode", exitCode);
            put(patch, "model", model);
            put(patch, "inputTokens", inputTokens);
            put(patch, "outputTokens", outputTokens);
            put(patch, "costUsd", costUsd);
            patch.put("durationMs", Math.min(durationMs, Integer.MAX_VALUE));
            return patch;
        }

        private static void put(Map<String, Object> patch, String name, Object value) {
            if (value != null) {
                patch.put(name, value);
            }
        }
    }

    private final Sandbox sandbox;
    private final Limits limits;
    private final ShellExecutor agent;
    private final ShellExecutor commands;

    /** @param sandbox the slot sandbox, or null when the host has none: context commands are then refused */
    public PromptExecutor(Sandbox sandbox) {
        this(sandbox, Limits.DEFAULT, Duration.ofSeconds(10));
    }

    /** @param grace the time between {@code SIGTERM} and {@code SIGKILL} */
    public PromptExecutor(Sandbox sandbox, Limits limits, Duration grace) {
        this.sandbox = sandbox;
        this.limits = Objects.requireNonNull(limits, "limits");
        this.agent = new ShellExecutor(ShellExecutor.DEFAULT_MAX_OUTPUT, grace);
        this.commands = new ShellExecutor(limits.maxOutput(), grace);
    }

    /** Starts a run. The transcript sink is written from other threads and is flushed, not closed. */
    public Execution start(Request request, OutputStream transcript) {
        Objects.requireNonNull(request, "request");
        Objects.requireNonNull(transcript, "transcript");
        Execution execution = new Execution(request, new Transcript(transcript));
        Thread.ofVirtual().name("prompt-run").start(execution::supervise);
        return execution;
    }

    /** A started run. */
    public final class Execution {

        private final Request request;
        private final Transcript transcript;
        private final CompletableFuture<Result> result = new CompletableFuture<>();
        private final List<Step> steps = new ArrayList<>();
        private final long started = System.nanoTime();
        private ShellExecutor.Execution current;
        private boolean canceled;
        private String promptSha256;

        private Execution(Request request, Transcript transcript) {
            this.request = request;
            this.transcript = transcript;
        }

        /** Kills what is running. Returns at once; {@link #await} reports the end. Safe from any thread. */
        public synchronized void cancel() {
            canceled = true;
            if (current != null) {
                current.cancel();
            }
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

        private synchronized boolean canceled() {
            return canceled;
        }

        private synchronized ShellExecutor.Execution track(ShellExecutor.Execution execution) {
            current = execution;
            if (canceled) {
                execution.cancel();
            }
            return execution;
        }

        private void supervise() {
            try {
                result.complete(run());
            } catch (InterruptedException | RuntimeException e) {
                cancel();
                result.completeExceptionally(e);
            }
        }

        private Duration remaining() {
            return request.timeout().minusNanos(System.nanoTime() - started);
        }

        private Result run() throws InterruptedException {
            List<PromptComposer.Context> contexts = new ArrayList<>();
            long phaseStarted = System.nanoTime();
            Step stopped = null;
            for (String command : request.contextCommands()) {
                if (canceled() || !remaining().isPositive()) {
                    break;
                }
                Duration phaseLeft = limits.phaseTimeout().minusNanos(System.nanoTime() - phaseStarted);
                Step step = step(command, min(min(limits.commandTimeout(), phaseLeft), remaining()), contexts);
                steps.add(step);
                if (step.status() != StepStatus.OK && !request.config().continueOnContextFailure()) {
                    stopped = step;
                    break;
                }
            }
            if (canceled()) {
                return ended("canceled", "canceled", null);
            }
            if (!remaining().isPositive()) {
                return ended("failed", "timeout", "the run timed out in the context phase");
            }
            if (stopped != null) {
                String reason = stopped.status() == StepStatus.DENIED ? "contextCommandDenied" : "contextCommandFailed";
                return ended("failed", reason, "context command " + stopped.status() + ": " + stopped.command());
            }
            return agent(PromptComposer.compose(request.preprompt(), request.spec(), contexts));
        }

        private Step step(String command, Duration timeout, List<PromptComposer.Context> contexts)
                throws InterruptedException {
            Instant start = Instant.now();
            List<String> argv = List.of();
            String denied = null;
            try {
                argv = ContextCommands.parse(command);
                if (!ContextCommands.allowed(argv, request.allowlist())) {
                    denied = "not on the pool's contextCommandAllowlist";
                } else if (sandbox == null) {
                    denied = "no slot sandbox on this runner";
                }
            } catch (IllegalArgumentException e) {
                denied = e.getMessage();
            }
            if (denied != null) {
                contexts.add(new PromptComposer.Context(command, -1, "[taskplan: refused: " + denied + "]"));
                return new Step(command, argv, StepStatus.DENIED, start, start, -1, 0, false, denied);
            }
            if (!timeout.isPositive()) {
                contexts.add(new PromptComposer.Context(command, -1, "[taskplan: not run: out of time]"));
                return new Step(command, argv, StepStatus.TIMEOUT, start, start, -1, 0, false, "out of time");
            }
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            ByteArrayOutputStream err = new ByteArrayOutputStream();
            ShellExecutor.Result run;
            try {
                run = track(commands.start(
                                sandbox.wrap(argv, request.dir()),
                                request.dir(),
                                this::scrub,
                                new byte[0],
                                timeout,
                                out,
                                err))
                        .await();
            } catch (UncheckedIOException e) {
                contexts.add(new PromptComposer.Context(command, -1, "[taskplan: could not be started]"));
                return new Step(command, argv, StepStatus.FAILED, start, Instant.now(), -1, 0, false, e.getMessage());
            }
            StepStatus status = switch (run.outcome()) {
                case TIMEOUT -> StepStatus.TIMEOUT;
                case CANCELED -> StepStatus.CANCELED;
                case EXITED -> run.exitCode() == 0 ? StepStatus.OK : StepStatus.FAILED;
            };
            String output = out.toString(StandardCharsets.UTF_8);
            if (status != StepStatus.OK) {
                output += err.toString(StandardCharsets.UTF_8);
            }
            contexts.add(new PromptComposer.Context(command, run.exitCode(), output));
            return new Step(
                    command,
                    argv,
                    status,
                    start,
                    Instant.now(),
                    run.exitCode(),
                    run.bytes() + run.errorBytes(),
                    run.truncated() || run.errorTruncated(),
                    null);
        }

        /** Keeps only {@code PATH} (absolute entries), {@code HOME}, {@code LANG} and the variables of the run. */
        private void scrub(Map<String, String> env) {
            env.keySet().retainAll(List.of("PATH", "HOME", "LANG"));
            // A relative entry would let a file of the checkout stand in for an allowed command.
            env.computeIfPresent(
                    "PATH",
                    (name, path) -> Arrays.stream(path.split(":"))
                            .filter(dir -> dir.startsWith("/"))
                            .collect(Collectors.joining(":")));
            ShellExecutor.environment(env, request.context());
        }

        private Result agent(String prompt) throws InterruptedException {
            byte[] input = prompt.getBytes(StandardCharsets.UTF_8);
            promptSha256 = sha256(input);
            record();
            ByteArrayOutputStream stdout = new ByteArrayOutputStream();
            ShellExecutor.Result run;
            try {
                run = track(agent.start(
                                request.config().command(),
                                request.dir(),
                                env -> ShellExecutor.environment(env, request.context()),
                                input,
                                remaining(),
                                transcript.alsoTo(stdout),
                                transcript))
                        .await();
            } catch (UncheckedIOException e) {
                return ended("failed", "error", e.getMessage());
            }
            AgentReport report = AgentReport.parse(stdout.toString(StandardCharsets.UTF_8));
            if (run.outcome() == Outcome.CANCELED) {
                return ended("canceled", "canceled", null, run.exitCode(), report);
            }
            if (run.outcome() == Outcome.TIMEOUT) {
                return ended("failed", "timeout", "the run timed out", run.exitCode(), report);
            }
            String problem = problem(run.exitCode(), report);
            return problem == null
                    ? ended("succeeded", null, null, run.exitCode(), report)
                    : ended("failed", "error", problem, run.exitCode(), report);
        }

        /** Writes the audit record of the context phase at the head of the transcript. */
        private void record() {
            Map<String, Object> line = new LinkedHashMap<>();
            line.put("type", "taskplan.context");
            line.put("promptSha256", promptSha256);
            line.put("steps", steps);
            byte[] json = (Json.write(line, false) + "\n").getBytes(StandardCharsets.UTF_8);
            transcript.write(json, 0, json.length);
            transcript.flush();
        }

        private Result ended(String phase, String reason, String message) {
            if (promptSha256 == null) {
                record();
            }
            return ended(phase, reason, message, null, null);
        }

        private Result ended(String phase, String reason, String message, Integer exitCode, AgentReport report) {
            return new Result(
                    phase,
                    reason,
                    message,
                    exitCode,
                    report == null ? null : report.summary(),
                    report == null ? null : report.model(),
                    report == null ? null : report.inputTokens(),
                    report == null ? null : report.outputTokens(),
                    report == null ? null : cost(report),
                    Duration.ofNanos(System.nanoTime() - started).toMillis(),
                    List.copyOf(steps),
                    promptSha256,
                    transcript.error);
        }

        private Double cost(AgentReport report) {
            if (report.costUsd() != null
                    || report.model() == null
                    || report.inputTokens() == null
                    || report.outputTokens() == null) {
                return report.costUsd();
            }
            PromptConfig.Price price = request.config().prices().get(report.model());
            if (price == null) {
                return null;
            }
            return (report.inputTokens() * price.inputUsdPerMillion()
                            + report.outputTokens() * price.outputUsdPerMillion())
                    / 1_000_000;
        }
    }

    private static String problem(int exitCode, AgentReport report) {
        if (exitCode != 0) {
            return "the agent exited with code " + exitCode;
        }
        if (report == null) {
            return "the agent printed no JSON result";
        }
        if (report.error()) {
            return "the agent reported an error";
        }
        return report.summary() == null ? "the agent gave no final message" : null;
    }

    /** The transcript sink, shared by stdout and stderr. A failure is remembered and does not stop the run. */
    private static final class Transcript extends OutputStream {

        private final OutputStream sink;
        private volatile String error;

        Transcript(OutputStream sink) {
            this.sink = sink;
        }

        @Override
        public void write(int b) {
            write(new byte[] {(byte) b}, 0, 1);
        }

        @Override
        public synchronized void write(byte[] buffer, int offset, int length) {
            if (error == null) {
                try {
                    sink.write(buffer, offset, length);
                } catch (IOException | RuntimeException e) {
                    error = String.valueOf(e.getMessage());
                }
            }
        }

        @Override
        public synchronized void flush() {
            if (error == null) {
                try {
                    sink.flush();
                } catch (IOException | RuntimeException e) {
                    error = String.valueOf(e.getMessage());
                }
            }
        }

        /** A sink that writes to {@code buffer} and to this transcript. */
        OutputStream alsoTo(ByteArrayOutputStream buffer) {
            return new OutputStream() {
                @Override
                public void write(int b) {
                    buffer.write(b);
                    Transcript.this.write(b);
                }

                @Override
                public void write(byte[] bytes, int offset, int length) {
                    buffer.write(bytes, offset, length);
                    Transcript.this.write(bytes, offset, length);
                }

                @Override
                public void flush() {
                    Transcript.this.flush();
                }
            };
        }
    }

    private static Duration min(Duration a, Duration b) {
        return a.compareTo(b) <= 0 ? a : b;
    }

    private static String sha256(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
