package org.taskplan.cli.cmd;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.Callable;
import org.taskplan.cli.TaskplanCommand;
import org.taskplan.cli.client.ExitCodes;
import org.taskplan.cli.config.ClientConfig;
import org.taskplan.cli.runner.RunTokens;
import org.taskplan.cli.runner.Runner;
import org.taskplan.cli.runner.RunnerLog;
import org.taskplan.client.api.ApiException;
import org.taskplan.client.http.HttpApiClient;
import picocli.CommandLine.Command;
import picocli.CommandLine.Model.CommandSpec;
import picocli.CommandLine.Option;
import picocli.CommandLine.ParameterException;
import picocli.CommandLine.ParentCommand;
import picocli.CommandLine.Spec;

/**
 * {@code taskplan runner --pool <id> [--slots N] [--root DIR] [--labels k=v,...] [--ttl 90s] [--retention 30d]} (PRD.md, Runner).
 *
 * <p>Runs until the process is signalled. Start registers the slot workspaces and takes their leases, then heartbeats and
 * informs on the tasks bound to them. SIGINT or SIGTERM drains the workspaces and releases the leases. Logs are JSON lines on
 * stderr; stdout stays empty. It exits with {@link ExitCodes#UNAVAILABLE} when no slot can be served any more. The runner authenticates with the API key in the usual way ({@code --token},
 * {@code TASKPLAN_TOKEN} or the config file).
 */
@Command(
        name = "runner",
        description = "Run a workspace runner for a pool: registers slots, heartbeats and watches bound tasks.")
public final class RunnerCommand implements Callable<Integer> {

    private static final String DEFAULT_ROOT = "/var/lib/taskplan";
    private static final String DEFAULT_TTL = "90s";

    @ParentCommand
    TaskplanCommand root;

    @Spec
    CommandSpec spec;

    @Option(names = "--pool", required = true, paramLabel = "<id>", description = "Workspace-pool id in the plan.")
    String pool;

    @Option(names = "--slots", paramLabel = "<n>", description = "Number of workspaces (slots) served (default 1).")
    int slots = 1;

    @Option(
            names = "--root",
            paramLabel = "<dir>",
            description = "Runner root directory; workspace paths are below it (default " + DEFAULT_ROOT + ").")
    String rootDir;

    @Option(
            names = "--labels",
            split = ",",
            paramLabel = "<k=v>",
            description = "Labels added to the workspaces (repeatable or comma-separated).")
    Map<String, String> labels;

    @Option(names = "--host", paramLabel = "<name>", description = "Machine name (default: this host's name).")
    String host;

    @Option(
            names = "--ttl",
            paramLabel = "<duration>",
            description = "Lease lifetime; heartbeats run every third of it (default " + DEFAULT_TTL + ").")
    String ttl;

    @Option(
            names = "--retention",
            paramLabel = "<duration>",
            description = "How long run logs and kept diffs stay under the root; 0 keeps them forever (default 30d).")
    String retention;

    @Override
    public Integer call() {
        ClientConfig config = root.config();
        if (config.plan() == null) {
            throw new ParameterException(
                    spec.commandLine(), "a plan is required: --plan, TASKPLAN_PLAN or the config file");
        }
        RunnerLog log = new RunnerLog(System.err, Clock.systemUTC());
        Runner.Config runnerConfig;
        try {
            Duration leaseTtl = Duration.parse(ClaimCommand.toIsoDuration(ttl == null ? DEFAULT_TTL : ttl));
            runnerConfig = new Runner.Config(
                    config.plan(),
                    pool,
                    slots,
                    Path.of(rootDir == null ? DEFAULT_ROOT : rootDir),
                    host == null ? localHostName() : host,
                    labels,
                    leaseTtl,
                    retention(retention));
        } catch (IllegalArgumentException e) {
            throw new ParameterException(spec.commandLine(), e.getMessage());
        }
        try (HttpApiClient http = HttpApiClient.builder(config.url())
                .token(config.token())
                .userAgent("taskplan-runner")
                .build()) {
            Runner runner = new Runner(
                    http, runnerConfig, log, Clock.systemUTC(), config.url(), new RunTokens(http, config.token()));
            Runtime.getRuntime().addShutdownHook(new Thread(runner::shutdown, "runner-shutdown"));
            runner.start();
            // Runs until a signal: the shutdown hook drains the workspaces and releases the leases.
            runner.awaitNoSlotLeft();
            return ExitCodes.UNAVAILABLE;
        } catch (ApiException e) {
            log.error("runner.failed", "status", e.status(), "message", e.getMessage());
            return e.status() == 401 || e.status() == 403 ? ExitCodes.AUTH : ExitCodes.UNAVAILABLE;
        } catch (IllegalStateException e) {
            log.error("runner.failed", "message", e.getMessage());
            return ExitCodes.UNAVAILABLE;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return ExitCodes.OK;
        }
    }

    private static Duration retention(String value) {
        if (value == null) {
            return Runner.Config.DEFAULT_RETENTION;
        }
        if (value.strip().equals("0")) {
            return Duration.ZERO;
        }
        try {
            return Duration.parse(ClaimCommand.toIsoDuration(value));
        } catch (IllegalArgumentException e) {
            // The shared parser speaks of --ttl.
            throw new IllegalArgumentException("--retention must be 0 or like 12h, 30d or P30D: " + value, e);
        }
    }

    private static String localHostName() {
        try {
            return InetAddress.getLocalHost().getHostName();
        } catch (UnknownHostException e) {
            return "localhost";
        }
    }
}
