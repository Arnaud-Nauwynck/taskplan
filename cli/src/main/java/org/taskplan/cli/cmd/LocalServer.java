package org.taskplan.cli.cmd;

import java.io.File;
import java.io.IOException;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Starts a local taskplan server for {@code taskplan server --local} (PRD.md, Deployment): the server jar runs detached from
 * this process, bound to 127.0.0.1, with the file backend in the data directory and a bootstrap admin token generated here
 * and handed to the server through the environment, so the CLI config file can be given the same token.
 *
 * <p>The server's output goes to {@value #LOG_FILE} in the data directory. Requires a Java runtime (JAVA_HOME or the
 * {@code java} on the PATH).
 */
public final class LocalServer {

    /** Port used when {@code --port} is not given. */
    public static final int DEFAULT_PORT = 8080;

    /** Environment variable that overrides the server jar location. */
    public static final String JAR_ENV = "TASKPLAN_SERVER_JAR";

    /**
     * Environment variable that gives the server its bootstrap admin token (Spring relaxed binding of
     * {@code taskplan.security.bootstrap-token}).
     */
    public static final String TOKEN_ENV = "TASKPLAN_SECURITY_BOOTSTRAPTOKEN";

    /** Name of the server jar, looked for next to the CLI and in the repository's build output. */
    public static final String JAR_NAME = "taskplan-server.jar";

    /** Log file of the server, in the data directory. */
    public static final String LOG_FILE = "server.log";

    /** Same prefix as the server's bootstrap tokens, so secret scanners recognise them. */
    static final String TOKEN_PREFIX = "tp_";

    static final Duration STARTUP_TIMEOUT = Duration.ofSeconds(60);

    private static final Duration POLL_INTERVAL = Duration.ofMillis(200);
    private static final int TOKEN_BYTES = 32;

    private LocalServer() {}

    /** A started server: its base URL, the bootstrap admin token and the data directory. */
    public record Started(String url, String token, Path dataDir, long pid) {}

    /** The data directory when {@code --data} is not given: {@code $XDG_DATA_HOME/taskplan}, else {@code ~/.local/share/taskplan}. */
    public static Path defaultDataDir(Map<String, String> env, String userHome) {
        String xdg = env.get("XDG_DATA_HOME");
        Path base = xdg == null || xdg.isBlank() ? Path.of(userHome, ".local", "share") : Path.of(xdg);
        return base.resolve("taskplan");
    }

    /** A new bootstrap admin token: the server's format, a prefix and 32 random bytes in base64url. */
    public static String newToken(SecureRandom random) {
        byte[] bytes = new byte[TOKEN_BYTES];
        random.nextBytes(bytes);
        return TOKEN_PREFIX + Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    /**
     * The server jar: {@value #JAR_ENV} when set, else {@value #JAR_NAME} next to the CLI, else the one in the repository's
     * build output ({@code server/target}, two levels above the CLI's directory).
     *
     * @param cliDirectory the directory of the CLI executable or jar, or null when unknown
     * @throws IllegalStateException when no such file exists
     */
    public static Path findServerJar(Map<String, String> env, Path cliDirectory) {
        String configured = env.get(JAR_ENV);
        if (configured != null && !configured.isBlank()) {
            Path jar = Path.of(configured);
            if (Files.isRegularFile(jar)) {
                return jar.toAbsolutePath();
            }
            throw new IllegalStateException(JAR_ENV + " points to a missing file: " + configured);
        }
        List<Path> candidates = new ArrayList<>();
        if (cliDirectory != null) {
            candidates.add(cliDirectory.resolve(JAR_NAME));
            candidates.add(cliDirectory
                    .resolve("..")
                    .resolve("..")
                    .resolve("server")
                    .resolve("target")
                    .resolve(JAR_NAME));
        }
        for (Path candidate : candidates) {
            Path normalized = candidate.toAbsolutePath().normalize();
            if (Files.isRegularFile(normalized)) {
                return normalized;
            }
        }
        throw new IllegalStateException("cannot find " + JAR_NAME + ": build it with 'make server' or set " + JAR_ENV);
    }

    /** The directory the running CLI was started from: of the native executable, or of the jar it runs from. */
    public static Path cliDirectory() {
        Optional<String> command = ProcessHandle.current().info().command();
        if (command.isPresent() && !isJavaBinary(command.get())) {
            return Path.of(command.get()).toAbsolutePath().getParent();
        }
        try {
            var source = LocalServer.class.getProtectionDomain().getCodeSource();
            if (source != null) {
                return Path.of(source.getLocation().toURI()).toAbsolutePath().getParent();
            }
        } catch (URISyntaxException | IllegalArgumentException e) {
            // Fall through: the caller then looks in the working directory only.
        }
        return null;
    }

    /** The command line that starts the server in the local profile. */
    public static List<String> serverCommand(String java, Path jar, int port, Path dataDir) {
        return List.of(
                java,
                "-jar",
                jar.toString(),
                "--spring.profiles.active=local",
                "--server.port=" + port,
                "--taskplan.data-dir=" + dataDir.toAbsolutePath());
    }

    /** The java executable: {@code $JAVA_HOME/bin/java} when JAVA_HOME is set, else {@code java} from the PATH. */
    public static String javaExecutable(Map<String, String> env) {
        String home = env.get("JAVA_HOME");
        return home == null || home.isBlank()
                ? "java"
                : Path.of(home, "bin", "java").toString();
    }

    /**
     * Starts the server detached: its output goes to the log file, and it outlives this process.
     *
     * @param environment variables added to the inherited environment (the bootstrap token, under {@value #TOKEN_ENV})
     * @throws IOException when the process cannot be started
     */
    public static Process launch(List<String> command, Path logFile, Map<String, String> environment)
            throws IOException {
        Files.createDirectories(logFile.toAbsolutePath().getParent());
        ProcessBuilder builder = new ProcessBuilder(command)
                .redirectErrorStream(true)
                .redirectOutput(ProcessBuilder.Redirect.appendTo(logFile.toFile()));
        builder.environment().putAll(environment);
        return builder.start();
    }

    /** Whether the server at {@code url} answers its health endpoint. Any failure counts as not healthy. */
    public static boolean isHealthy(HttpClient http, String url) {
        try {
            HttpRequest request = HttpRequest.newBuilder(URI.create(url + "/actuator/health"))
                    .timeout(Duration.ofSeconds(2))
                    .GET()
                    .build();
            HttpResponse<Void> response = http.send(request, HttpResponse.BodyHandlers.discarding());
            return response.statusCode() == 200;
        } catch (IOException | IllegalArgumentException e) {
            return false;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    /**
     * Waits until the server answers its health endpoint.
     *
     * @throws IllegalStateException when the process exits first, or the timeout passes
     */
    public static void awaitHealthy(HttpClient http, String url, Process process, Path logFile, Duration timeout) {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (true) {
            if (isHealthy(http, url)) {
                return;
            }
            if (!process.isAlive()) {
                throw new IllegalStateException(
                        "the server stopped during startup (exit code " + process.exitValue() + "); see " + logFile);
            }
            if (System.nanoTime() > deadline) {
                throw new IllegalStateException(
                        "the server did not become healthy within " + timeout.toSeconds() + " s; see " + logFile);
            }
            try {
                Thread.sleep(POLL_INTERVAL.toMillis());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("interrupted while waiting for the server", e);
            }
        }
    }

    /** The base URL of a local server on {@code port}. */
    public static String url(int port) {
        return "http://127.0.0.1:" + port;
    }

    /** The log file of a server with this data directory. */
    public static Path logFile(Path dataDir) {
        return dataDir.resolve(LOG_FILE);
    }

    private static boolean isJavaBinary(String command) {
        String name = new File(command).getName();
        return name.equals("java") || name.equals("java.exe");
    }
}
