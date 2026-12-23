package org.taskplan.cli.cmd;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.taskplan.cli.Main;
import org.taskplan.client.Json;
import picocli.CommandLine;
import tools.jackson.core.type.TypeReference;

class ConfigViewCommandTest {

    private final StringWriter out = new StringWriter();
    private final StringWriter err = new StringWriter();

    private int run(String... args) {
        CommandLine cli = Main.newCommandLine();
        cli.setOut(new PrintWriter(out, true));
        cli.setErr(new PrintWriter(err, true));
        return cli.execute(args);
    }

    @Test
    void viewPrintsEffectiveConfigWithTokenMasked() {
        int code = run("--server", "http://example:8080", "--token", "super-secret", "config", "view");

        assertThat(code).isZero();
        Map<String, Object> json = Json.mapper().readValue(out.toString(), new TypeReference<Map<String, Object>>() {});
        assertThat(json).containsEntry("url", "http://example:8080").containsEntry("token", "****");
        assertThat(json.keySet()).containsExactly("url", "token", "agent", "plan", "configFile");
        assertThat(out.toString()).doesNotContain("super-secret");
        assertThat(err.toString()).isEmpty();
    }

    @Test
    void configWithoutSubcommandIsAUsageError() {
        assertThat(run("config")).isEqualTo(2);
        assertThat(out.toString()).isEmpty();
        assertThat(err.toString()).contains("Missing subcommand");
    }
}
