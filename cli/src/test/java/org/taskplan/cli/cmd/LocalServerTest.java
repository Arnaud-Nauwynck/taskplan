package org.taskplan.cli.cmd;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.StringWriter;
import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.taskplan.cli.Main;
import org.taskplan.cli.config.ConfigFile;
import picocli.CommandLine;

class LocalServerTest {

    @TempDir
    Path dir;

    private HttpServer health;

    @AfterEach
    void stopHealth() {
        if (health != null) {
            health.stop(0);
        }
    }

    @Test
    void tokenHasTheServerFormat() {
        String token = LocalServer.newToken(new SecureRandom());

        assertThat(token).startsWith("tp_");
        // 32 bytes in unpadded base64url: 43 characters after the prefix.
        assertThat(token.substring(3)).matches("[A-Za-z0-9_-]{43}");
        assertThat(LocalServer.newToken(new SecureRandom())).isNotEqualTo(token);
    }

    @Test
    void dataDirFollowsXdgThenHome() {
        assertThat(LocalServer.defaultDataDir(Map.of("XDG_DATA_HOME", "/xdg"), "/home/u"))
                .isEqualTo(Path.of("/xdg/taskplan"));
        assertThat(LocalServer.defaultDataDir(Map.of("XDG_DATA_HOME", " "), "/home/u"))
                .isEqualTo(Path.of("/home/u/.local/share/taskplan"));
        assertThat(LocalServer.defaultDataDir(Map.of(), "/home/u")).isEqualTo(Path.of("/home/u/.local/share/taskplan"));
    }

    @Test
    void serverCommandSelectsTheLocalProfileAndPort() {
        List<String> command =
                LocalServer.serverCommand("java", Path.of("/opt/taskplan-server.jar"), 9090, Path.of("/data"));

        assertThat(command)
                .containsExactly(
                        "java",
                        "-jar",
                        "/opt/taskplan-server.jar",
                        "--spring.profiles.active=local",
                        "--server.port=9090",
                        "--taskplan.data-dir=/data");
    }

    @Test
    void javaExecutableUsesJavaHome() {
        assertThat(LocalServer.javaExecutable(Map.of("JAVA_HOME", "/jdk"))).isEqualTo("/jdk/bin/java");
        assertThat(LocalServer.javaExecutable(Map.of())).isEqualTo("java");
    }

    @Test
    void serverJarFromEnvironmentWins() throws IOException {
        Path jar = Files.writeString(dir.resolve("custom.jar"), "x");
        Path cliDir = Files.createDirectories(dir.resolve("cli"));
        Files.writeString(cliDir.resolve(LocalServer.JAR_NAME), "x");

        assertThat(LocalServer.findServerJar(Map.of(LocalServer.JAR_ENV, jar.toString()), cliDir))
                .isEqualTo(jar.toAbsolutePath());
    }

    @Test
    void serverJarMissingFromEnvironmentIsAnError() {
        assertThatThrownBy(() -> LocalServer.findServerJar(
                        Map.of(LocalServer.JAR_ENV, dir.resolve("none.jar").toString()), dir))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining(LocalServer.JAR_ENV);
    }

    @Test
    void serverJarNextToCliOrInRepositoryBuildOutput() throws IOException {
        Path bin = Files.createDirectories(dir.resolve("repo/cli/bin"));
        Path build = Files.createDirectories(dir.resolve("repo/server/target"));
        Path jar = Files.writeString(build.resolve(LocalServer.JAR_NAME), "x");

        assertThat(LocalServer.findServerJar(Map.of(), bin))
                .isEqualTo(jar.toAbsolutePath().normalize());

        Files.writeString(bin.resolve(LocalServer.JAR_NAME), "x");
        assertThat(LocalServer.findServerJar(Map.of(), bin))
                .isEqualTo(bin.resolve(LocalServer.JAR_NAME).toAbsolutePath());
    }

    @Test
    void serverJarNotFoundNamesTheBuildTarget() {
        assertThatThrownBy(() -> LocalServer.findServerJar(Map.of(), dir))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("make server");
    }

    @Test
    void awaitHealthyReturnsOnceTheHealthEndpointAnswers() throws IOException {
        String url = startHealth(200);
        Process alive = sleeping();

        try {
            LocalServer.awaitHealthy(
                    HttpClient.newHttpClient(), url, alive, dir.resolve("server.log"), Duration.ofSeconds(5));
        } finally {
            alive.destroy();
        }
    }

    @Test
    void awaitHealthyFailsWhenTheProcessExits() throws IOException, InterruptedException {
        String url = "http://127.0.0.1:1";
        Process exited = new ProcessBuilder("sh", "-c", "exit 3").start();
        exited.waitFor();

        assertThatThrownBy(() -> LocalServer.awaitHealthy(
                        HttpClient.newHttpClient(), url, exited, dir.resolve("server.log"), Duration.ofSeconds(5)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("exit code 3")
                .hasMessageContaining("server.log");
    }

    @Test
    void awaitHealthyTimesOut() throws IOException {
        String url = startHealth(503);
        Process alive = sleeping();

        try {
            assertThatThrownBy(() -> LocalServer.awaitHealthy(
                            HttpClient.newHttpClient(), url, alive, dir.resolve("server.log"), Duration.ofMillis(600)))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("did not become healthy");
        } finally {
            alive.destroy();
        }
    }

    @Test
    void configUpdateKeepsOtherLinesAndReplacesKeys() throws IOException {
        Path file = dir.resolve("config.yaml");
        Files.writeString(file, "# mine\nagent: bob\nurl: http://old:1\n  nested: 1\ntoken: old\ntoken: older\n");

        ConfigFile.update(file, Map.of("url", "http://127.0.0.1:8080", "token", "tp_new"));

        assertThat(Files.readString(file))
                .isEqualTo("# mine\nagent: bob\nurl: \"http://127.0.0.1:8080\"\n  nested: 1\ntoken: \"tp_new\"\n");
        assertThat(ConfigFile.read(file))
                .containsEntry("url", "http://127.0.0.1:8080")
                .containsEntry("token", "tp_new");
        assertThat(ConfigFile.read(file)).containsEntry("agent", "bob");
    }

    @Test
    void configUpdateCreatesTheFileWithOwnerOnlyPermissions() throws IOException {
        Path file = dir.resolve("sub/taskplan/config.yaml");

        ConfigFile.update(file, Map.of("url", "http://127.0.0.1:8080", "token", "tp_x"));

        assertThat(ConfigFile.read(file)).containsEntry("token", "tp_x");
        if (Files.getFileStore(file).supportsFileAttributeView("posix")) {
            assertThat(Files.getPosixFilePermissions(file))
                    .isEqualTo(java.nio.file.attribute.PosixFilePermissions.fromString("rw-------"));
        }
    }

    @Test
    void configUpdateRejectsQuotesInValues() {
        assertThatThrownBy(() -> ConfigFile.update(dir.resolve("c.yaml"), Map.of("token", "a\"b")))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void serverCommandRequiresLocal() {
        StringWriter err = new StringWriter();
        CommandLine commandLine = Main.newCommandLine();
        commandLine.setErr(new java.io.PrintWriter(err));
        commandLine.setOut(new java.io.PrintWriter(new StringWriter()));

        int code = commandLine.execute("server");

        assertThat(code).isEqualTo(2);
        assertThat(err.toString()).contains("--local");
    }

    private String startHealth(int status) throws IOException {
        health = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        health.createContext("/actuator/health", exchange -> {
            byte[] body = "{}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(status, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        health.start();
        return "http://127.0.0.1:" + health.getAddress().getPort();
    }

    /** A process that stays alive until the test destroys it. */
    private static Process sleeping() throws IOException {
        return new ProcessBuilder("sleep", "30").start();
    }
}
