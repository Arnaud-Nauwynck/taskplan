package org.taskplan.cli.cmd;

import java.io.IOException;
import java.net.http.HttpClient;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.Callable;
import org.taskplan.cli.TaskplanCommand;
import org.taskplan.cli.client.ExitCodes;
import org.taskplan.cli.config.ConfigFile;
import org.taskplan.client.Json;
import picocli.CommandLine.Command;
import picocli.CommandLine.Model.CommandSpec;
import picocli.CommandLine.Option;
import picocli.CommandLine.ParameterException;
import picocli.CommandLine.ParentCommand;
import picocli.CommandLine.Spec;

/**
 * {@code taskplan server --local}: starts a server on this machine and points the client config at it. Prints
 * {@code {"url", "token", "dataDir"}} on stdout; the server keeps running after the command exits.
 */
@Command(
        name = "server",
        description = "Start a taskplan server on this machine (--local) and configure the client to use it.",
        mixinStandardHelpOptions = false)
public class ServerCommand implements Callable<Integer> {

    @ParentCommand
    TaskplanCommand root;

    @Spec
    CommandSpec spec;

    @Option(
            names = "--local",
            description = "Start a local server: 127.0.0.1 only, file backend, bootstrap admin token.")
    boolean local;

    @Option(
            names = "--data",
            paramLabel = "<dir>",
            description = "Data directory (default: $XDG_DATA_HOME/taskplan or ~/.local/share/taskplan).")
    Path data;

    @Option(
            names = "--port",
            paramLabel = "<n>",
            description = "Port on 127.0.0.1 (default: " + LocalServer.DEFAULT_PORT + ").")
    Integer port;

    @Override
    public Integer call() {
        if (!local) {
            throw new ParameterException(
                    spec.commandLine(), "give --local: only a local server is started by this command");
        }
        int listenPort = port == null ? LocalServer.DEFAULT_PORT : port;
        if (listenPort < 1 || listenPort > 65535) {
            throw new ParameterException(spec.commandLine(), "--port must be between 1 and 65535");
        }
        Map<String, String> env = System.getenv();
        Path dataDir =
                data == null ? LocalServer.defaultDataDir(env, System.getProperty("user.home")) : data.toAbsolutePath();
        String url = LocalServer.url(listenPort);
        HttpClient http =
                HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();
        if (LocalServer.isHealthy(http, url)) {
            spec.commandLine()
                    .getErr()
                    .println("taskplan: a server already answers at " + url + "; stop it or give another --port");
            return ExitCodes.CONFLICT;
        }

        String token = LocalServer.newToken(new SecureRandom());
        Process process;
        try {
            process = LocalServer.launch(
                    LocalServer.serverCommand(
                            LocalServer.javaExecutable(env),
                            LocalServer.findServerJar(env, LocalServer.cliDirectory()),
                            listenPort,
                            dataDir),
                    LocalServer.logFile(dataDir),
                    Map.of(LocalServer.TOKEN_ENV, token));
        } catch (IllegalStateException | IOException e) {
            return fail("cannot start the server: " + e.getMessage());
        }

        try {
            LocalServer.awaitHealthy(http, url, process, LocalServer.logFile(dataDir), LocalServer.STARTUP_TIMEOUT);
        } catch (IllegalStateException e) {
            // Do not leave a half-started server behind.
            process.destroy();
            return fail(e.getMessage());
        }

        Path configFile = ConfigFile.defaultPath(env, System.getProperty("user.home"));
        try {
            ConfigFile.update(configFile, Map.of("url", url, "token", token));
        } catch (RuntimeException e) {
            return fail("the server runs at " + url + " but the config file was not written: " + e.getMessage());
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("url", url);
        out.put("token", token);
        out.put("dataDir", dataDir.toString());
        spec.commandLine().getOut().println(Json.write(out, root.options().pretty()));
        spec.commandLine()
                .getErr()
                .println("taskplan: local server started (pid " + process.pid() + "), log "
                        + LocalServer.logFile(dataDir) + ", config " + configFile + " updated");
        return ExitCodes.OK;
    }

    private Integer fail(String message) {
        spec.commandLine().getErr().println("taskplan: " + message);
        return ExitCodes.UNAVAILABLE;
    }
}
