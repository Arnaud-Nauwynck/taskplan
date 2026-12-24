package org.taskplan.cli.runner;

import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import org.taskplan.cli.runner.ShellExecutor.Result;
import org.taskplan.cli.runner.ShellExecutor.RunContext;

/**
 * The {@code container} executor (PRD-technical.md, Runner): runs the task's command in a container started by the Docker
 * or Podman CLI.
 *
 * <p>The command is {@code <image> [args...]}, split on white space (no shell quoting). The slot directory is bind-mounted
 * at {@link #WORKDIR} and is the working directory; the mount is read-only for a {@code readOnly} run. Standard streams
 * and the exit code are those of the engine's {@code run} client, which reports the container's exit code. The
 * environment is the run's {@code TASKPLAN_*} variables only, passed by name so that the token never appears in the
 * argument list. Network, CPU and memory limits come from the pool through {@link Options}.
 *
 * <p>The run has the same timeout, process-group kill and output cap as {@link ShellExecutor}, which it uses to start
 * the engine client. Killing the client does not stop the container, so the container is also force-removed when the run
 * ends (this also covers the {@code --rm} flag not running after a kill). That removal is best effort.
 *
 * <p>The engine is detected from {@code PATH} by {@link #detectEngine()}: a runner advertises {@code container} only when
 * one is present. Thread safe.
 */
public final class ContainerExecutor {

    /** Where the slot directory is mounted inside the container, and the working directory of the command. */
    public static final String WORKDIR = "/workspace";

    /** How long the removal of a container may take. */
    private static final Duration REMOVE_TIMEOUT = Duration.ofSeconds(30);

    /** The engines, in the order they are looked for. */
    static final List<String> ENGINES = List.of("docker", "podman");

    private static final Pattern CPUS = Pattern.compile("[0-9]+(\\.[0-9]+)?");
    private static final Pattern MEMORY = Pattern.compile("[0-9]+[bBkKmMgG]?");
    private static final Pattern NAME_CHARS = Pattern.compile("[^A-Za-z0-9_.-]");

    /** The network policy of a pool. */
    public enum Network {
        /** No network: {@code --network none}. */
        NONE("none"),
        /** The engine's default bridge network. */
        BRIDGE("bridge");

        private final String flag;

        Network(String flag) {
            this.flag = flag;
        }
    }

    /**
     * The limits and policy of a container run, from the pool.
     *
     * @param network the network policy
     * @param cpus the CPU limit (for example {@code 2} or {@code 0.5}), or null for none
     * @param memory the memory limit (for example {@code 512m}), or null for none
     */
    public record Options(Network network, String cpus, String memory) {

        /** No network, no limits. */
        public static final Options DEFAULT = new Options(Network.NONE, null, null);

        public Options {
            Objects.requireNonNull(network, "network");
            if (cpus != null && !CPUS.matcher(cpus).matches()) {
                throw new IllegalArgumentException("invalid cpus: " + cpus);
            }
            if (memory != null && !MEMORY.matcher(memory).matches()) {
                throw new IllegalArgumentException("invalid memory: " + memory);
            }
        }
    }

    private final String engine;
    private final ShellExecutor shell;

    /** An executor that starts containers with {@code engine} (the name or path of the CLI, such as {@code docker}). */
    public ContainerExecutor(String engine, ShellExecutor shell) {
        this.engine = Objects.requireNonNull(engine, "engine");
        this.shell = Objects.requireNonNull(shell, "shell");
    }

    /**
     * The first container engine found in {@code PATH}, Docker before Podman, or empty when there is none.
     *
     * @param path the search path, as in the {@code PATH} variable
     */
    public static Optional<String> detectEngine(String path) {
        if (path == null) {
            return Optional.empty();
        }
        for (String engine : ENGINES) {
            for (String dir : path.split(":")) {
                if (!dir.isEmpty() && Files.isExecutable(Path.of(dir, engine))) {
                    return Optional.of(engine);
                }
            }
        }
        return Optional.empty();
    }

    /** {@link #detectEngine(String)} on the runner's {@code PATH}. */
    public static Optional<String> detectEngine() {
        return detectEngine(System.getenv("PATH"));
    }

    /**
     * Starts the command in a container.
     *
     * @param command {@code <image> [args...]}
     * @param readOnly whether the slot is mounted read-only
     * @param dir the slot directory, mounted at {@link #WORKDIR}; its path must not contain {@code :}
     * @throws IllegalArgumentException when the command is empty or the path cannot be mounted
     * @throws UncheckedIOException when the engine cannot be started
     */
    public Execution start(
            String command,
            boolean readOnly,
            Options options,
            Path dir,
            RunContext context,
            Duration timeout,
            OutputStream sink) {
        List<String> argv = argv(engine, containerName(context.run()), command, readOnly, options, dir, context);
        ShellExecutor.Execution execution =
                shell.start(argv, dir, env -> RunEnvironment.apply(env, context), new byte[0], timeout, sink, null);
        return new Execution(execution, engine, containerName(context.run()));
    }

    /** The name of the container of a taskrun: {@code taskplan-<run>}, with the characters the engines refuse replaced. */
    static String containerName(String run) {
        return "taskplan-" + NAME_CHARS.matcher(run).replaceAll("-");
    }

    /** The engine command line of a run. Package-private for tests, which need no engine. */
    static List<String> argv(
            String engine,
            String name,
            String command,
            boolean readOnly,
            Options options,
            Path dir,
            RunContext context) {
        String[] words = Objects.requireNonNull(command, "command").trim().split("\\s+");
        if (words.length == 0 || words[0].isEmpty()) {
            throw new IllegalArgumentException("the container command needs an image");
        }
        // Words before the image are options of the engine (--privileged, -v /:/host); those after it are not.
        if (words[0].startsWith("-")) {
            throw new IllegalArgumentException("the container image must not start with '-': " + words[0]);
        }
        String source = dir.toAbsolutePath().toString();
        if (source.contains(":")) {
            throw new IllegalArgumentException("the slot path cannot be mounted: " + source);
        }
        List<String> argv = new ArrayList<>();
        argv.add(engine);
        argv.add("run");
        argv.add("--rm");
        argv.add("--name");
        argv.add(name);
        argv.add("--network");
        argv.add(options.network().flag);
        if (options.cpus() != null) {
            argv.add("--cpus");
            argv.add(options.cpus());
        }
        if (options.memory() != null) {
            argv.add("--memory");
            argv.add(options.memory());
        }
        argv.add("-v");
        argv.add(source + ":" + WORKDIR + (readOnly ? ":ro" : ""));
        argv.add("-w");
        argv.add(WORKDIR);
        // Passed by name: the engine reads the values from the environment it is started with.
        for (String variable : RunEnvironment.variables(context).keySet()) {
            argv.add("-e");
            argv.add(variable);
        }
        argv.addAll(List.of(words));
        return argv;
    }

    /**
     * Removes the container by name, best effort: the engine's answer is not checked, as a container that already went is
     * not an error. The run's result is reported whatever happens here, so a failure to start the engine is not thrown.
     */
    private static void remove(String engine, String name) {
        try {
            Process process = new ProcessBuilder(engine, "rm", "-f", name)
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                    .redirectError(ProcessBuilder.Redirect.DISCARD)
                    .start();
            if (!process.waitFor(REMOVE_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS)) {
                process.destroyForcibly();
            }
        } catch (IOException e) {
            // The engine cannot be started now: nothing to remove that the run's own --rm did not already handle.
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * A started container run. {@link #cancel} stops it; {@link #await} waits for the end, then removes the container.
     */
    public final class Execution {

        private final ShellExecutor.Execution execution;
        private final String engine;
        private final String name;
        private Result result;

        private Execution(ShellExecutor.Execution execution, String engine, String name) {
            this.execution = execution;
            this.engine = engine;
            this.name = name;
        }

        /** Stops the run. Returns at once; {@link #await} reports the end. Safe from any thread. */
        public void cancel() {
            execution.cancel();
        }

        /**
         * Waits for the run to end, then removes its container.
         *
         * @throws InterruptedException when the waiting thread is interrupted; the run is then canceled
         */
        public synchronized Result await() throws InterruptedException {
            if (result == null) {
                try {
                    result = execution.await();
                } finally {
                    remove(engine, name);
                }
            }
            return result;
        }
    }
}
