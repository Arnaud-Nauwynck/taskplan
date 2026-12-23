package org.taskplan.cli;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.taskplan.client.Json;
import picocli.CommandLine;
import tools.jackson.core.type.TypeReference;

class VersionCommandTest {

    private final StringWriter out = new StringWriter();
    private final StringWriter err = new StringWriter();

    private int run(String... args) {
        CommandLine cli = Main.newCommandLine();
        cli.setOut(new PrintWriter(out, true));
        cli.setErr(new PrintWriter(err, true));
        return cli.execute(args);
    }

    @Test
    void versionPrintsJsonOnStdout() {
        int code = run("version");

        assertThat(code).isZero();
        Map<String, Object> json = Json.mapper().readValue(out.toString(), new TypeReference<Map<String, Object>>() {});
        assertThat(json.keySet()).containsExactly("version", "commit", "javaVersion");
        assertThat(json.get("version")).isEqualTo("0.1.0-SNAPSHOT");
        assertThat(out.toString().trim()).doesNotContain("\n");
        assertThat(err.toString()).isEmpty();
    }

    @Test
    void prettyIndentsAndIsAcceptedBeforeOrAfterTheCommand() {
        assertThat(run("--pretty", "version")).isZero();
        assertThat(out.toString().trim()).contains("\n");

        out.getBuffer().setLength(0);
        assertThat(run("version", "--pretty")).isZero();
        assertThat(out.toString().trim()).contains("\n");
    }

    @Test
    void missingCommandIsAUsageErrorWithNothingOnStdout() {
        int code = run();

        assertThat(code).isEqualTo(2);
        assertThat(out.toString()).isEmpty();
        assertThat(err.toString()).contains("Missing command");
    }
}
