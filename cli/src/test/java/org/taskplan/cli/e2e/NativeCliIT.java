package org.taskplan.cli.e2e;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.taskplan.cli.cmd.LocalServer;
import org.taskplan.client.Json;
import tools.jackson.databind.JsonNode;

/**
 * Checks the native executable against the portable jar: {@code version} prints the same JSON, and reports the median
 * startup time of both. Both must be built by the same JDK and the jar run by it, as {@code javaVersion} is compared.
 *
 * <p>Runs only with {@code -Dtaskplan.e2e=true} and a native executable in {@code -Dtaskplan.cli.binary} (see
 * {@code make cli-native test-e2e}).
 */
@EnabledIfSystemProperty(named = "taskplan.e2e", matches = "true")
@EnabledIfSystemProperty(named = CliGoldenIT.CLI_BINARY_PROPERTY, matches = ".+")
class NativeCliIT {

    private static final int RUNS = 30;

    @Test
    void versionMatchesTheJar() throws IOException, InterruptedException {
        for (List<String> args : List.of(List.of("version"), List.of("--pretty", "version"))) {
            String fromNative = run(nativeCommand(), args);
            assertThat(fromNative).isEqualTo(run(jarCommand(), args));
            JsonNode json = Json.mapper().readTree(fromNative);
            // "unknown" means version.properties is missing from the image.
            assertThat(Json.text(json.path("version"))).isNotNull().isNotEqualTo("unknown");
            assertThat(Json.text(json.path("commit"))).isNotNull();
            assertThat(Json.text(json.path("javaVersion"))).isNotNull();
        }
    }

    @Test
    void reportsStartupTime() throws IOException, InterruptedException {
        System.out.printf(
                "taskplan version, median of %d runs: native %.1f ms, jar %.1f ms%n",
                RUNS, medianMillis(nativeCommand()), medianMillis(jarCommand()));
    }

    private static double medianMillis(List<String> command) throws IOException, InterruptedException {
        long[] nanos = new long[RUNS];
        for (int i = 0; i < RUNS; i++) {
            long start = System.nanoTime();
            run(command, List.of("version"));
            nanos[i] = System.nanoTime() - start;
        }
        Arrays.sort(nanos);
        return (nanos[(RUNS - 1) / 2] + nanos[RUNS / 2]) / 2e6;
    }

    private static List<String> nativeCommand() {
        return List.of(Path.of(System.getProperty(CliGoldenIT.CLI_BINARY_PROPERTY))
                .toAbsolutePath()
                .toString());
    }

    private static List<String> jarCommand() {
        Path jar = Path.of(System.getProperty(CliGoldenIT.CLI_JAR_PROPERTY, "target/taskplan.jar"));
        return List.of(
                LocalServer.javaExecutable(System.getenv()),
                "-jar",
                jar.toAbsolutePath().toString());
    }

    private static String run(List<String> command, List<String> args) throws IOException, InterruptedException {
        List<String> full = new ArrayList<>(command);
        full.addAll(args);
        Process process = new ProcessBuilder(full)
                .redirectError(ProcessBuilder.Redirect.INHERIT)
                .start();
        String stdout;
        try (InputStream out = process.getInputStream()) {
            stdout = new String(out.readAllBytes(), StandardCharsets.UTF_8);
        }
        assertThat(process.waitFor(120, TimeUnit.SECONDS))
                .as("exit of %s", full)
                .isTrue();
        assertThat(process.exitValue()).as("exit code of %s", full).isZero();
        return stdout;
    }
}
