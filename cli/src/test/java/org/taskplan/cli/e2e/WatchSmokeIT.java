package org.taskplan.cli.e2e;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.io.TempDir;
import org.taskplan.cli.cmd.LocalServer;
import org.taskplan.client.Json;

/**
 * Smoke test of a watch through the client library ({@code HttpApiClient}), as the CLI ships it: {@code taskplan logs -f}
 * follows a running taskrun on a real server and must print a chunk stored after it started. Like {@link CliGoldenIT}, it
 * runs the native executable when {@code -Dtaskplan.cli.binary} names one (so it checks the library's native-image
 * configuration), else the portable jar.
 */
@EnabledIfSystemProperty(named = "taskplan.e2e", matches = "true")
class WatchSmokeIT {

    private static final String PLAN = "smoke";
    private static final Duration WAIT = Duration.ofSeconds(30);

    @TempDir
    Path tempDir;

    private final HttpClient http = HttpClient.newHttpClient();
    private String serverUrl;
    private String token;

    @Test
    void followingLogsDeliversChunksThroughAWatch() throws IOException, InterruptedException {
        Path jar = Path.of(System.getProperty(CliGoldenIT.SERVER_JAR_PROPERTY, "../server/target/taskplan-server.jar"))
                .toAbsolutePath();
        int port;
        try (ServerSocket socket = new ServerSocket(0)) {
            port = socket.getLocalPort();
        }
        serverUrl = LocalServer.url(port);
        token = LocalServer.newToken(new SecureRandom());
        Path dataDir = tempDir.resolve("data");
        Process server = LocalServer.launch(
                LocalServer.serverCommand(LocalServer.javaExecutable(System.getenv()), jar, port, dataDir),
                LocalServer.logFile(dataDir),
                Map.of(LocalServer.TOKEN_ENV, token));
        try {
            LocalServer.awaitHealthy(http, serverUrl, server, LocalServer.logFile(dataDir), Duration.ofSeconds(120));
            follow();
        } finally {
            server.destroy();
            server.waitFor(30, TimeUnit.SECONDS);
        }
    }

    private void follow() throws IOException, InterruptedException {
        send("POST", "/plans", "{\"id\":\"" + PLAN + "\"}");
        String run = Json.mapper()
                .readTree(send(
                        "POST",
                        "/plans/" + PLAN + "/taskrun",
                        "{\"workspace\":\"host/pool/slot-1\",\"executor\":\"shell\",\"command\":\"true\","
                                + "\"access\":\"readOnly\",\"phase\":\"running\"}"))
                .path("id")
                .asString();
        storeChunk(run, 0, "first");

        Process cli = CliGoldenIT.Cli.builder(
                        List.of("--server", serverUrl, "--token", token, "--plan", PLAN, "logs", run, "-f"), tempDir)
                .redirectError(tempDir.resolve("cli.err").toFile())
                .start();
        try {
            BlockingQueue<String> lines = new LinkedBlockingQueue<>();
            Thread.ofVirtual().start(() -> {
                try (BufferedReader out =
                        new BufferedReader(new InputStreamReader(cli.getInputStream(), StandardCharsets.UTF_8))) {
                    out.lines().forEach(lines::add);
                } catch (IOException | java.io.UncheckedIOException e) {
                    // the process was destroyed: the assertions report what is missing
                }
            });
            assertThat(content(lines)).isEqualTo("first");

            // The run is still running: only the watch can deliver this chunk.
            storeChunk(run, 1, "second");
            assertThat(content(lines)).isEqualTo("second");

            send("PATCH", "/plans/" + PLAN + "/taskrun/" + run.replace(":", "%3A"), "{\"phase\":\"succeeded\"}");
            assertThat(cli.waitFor(WAIT.toSeconds(), TimeUnit.SECONDS)).isTrue();
            assertThat(cli.exitValue()).isZero();
        } finally {
            cli.destroyForcibly();
        }
    }

    private static String content(BlockingQueue<String> lines) throws InterruptedException {
        String line = lines.poll(WAIT.toSeconds(), TimeUnit.SECONDS);
        assertThat(line).as("a chunk line on stdout").isNotNull();
        return Json.mapper().readTree(line).path("content").asString();
    }

    private void storeChunk(String run, int chunk, String content) throws IOException, InterruptedException {
        send(
                "POST",
                "/plans/" + PLAN + "/artifact",
                "{\"kind\":\"log\",\"contentType\":\"text/plain\",\"content\":\"" + content + "\",\"chunk\":" + chunk
                        + ",\"taskrun\":\"" + run + "\",\"labels\":{\"taskrun\":\"" + run + "\"}}");
    }

    private String send(String method, String path, String body) throws IOException, InterruptedException {
        HttpResponse<String> response = http.send(
                HttpRequest.newBuilder(URI.create(serverUrl + "/api/v1" + path))
                        .method(method, HttpRequest.BodyPublishers.ofString(body))
                        .header("Authorization", "Bearer " + token)
                        .header(
                                "Content-Type",
                                "PATCH".equals(method) ? "application/merge-patch+json" : "application/json")
                        .timeout(WAIT)
                        .build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode())
                .as("%s %s: %s", method, path, response.body())
                .isBetween(200, 299);
        return response.body();
    }
}
