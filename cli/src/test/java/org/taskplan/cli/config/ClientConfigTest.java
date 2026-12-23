package org.taskplan.cli.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ClientConfigTest {

    @TempDir
    Path dir;

    private static GlobalOptions flags(String server, String token, String plan, String agent) {
        GlobalOptions options = new GlobalOptions();
        options.server = server;
        options.token = token;
        options.plan = plan;
        options.agent = agent;
        return options;
    }

    private Path configFile(String content) throws IOException {
        Path file = dir.resolve("config.yaml");
        Files.writeString(file, content);
        return file;
    }

    @Test
    void defaultsApplyWhenNothingIsSet() {
        ClientConfig config =
                ClientConfig.resolve(flags(null, null, null, null), Map.of(), dir.resolve("missing.yaml"));

        assertThat(config.url()).isEqualTo("http://localhost:8080");
        assertThat(config.token()).isNull();
        assertThat(config.agent()).isNull();
        assertThat(config.plan()).isNull();
    }

    @Test
    void flagBeatsEnvBeatsFileBeatsDefault() throws IOException {
        Path file = configFile("url: http://file\ntoken: file-token\nagent: file-agent\nplan: file-plan\n");
        Map<String, String> env = Map.of("TASKPLAN_URL", "http://env", "TASKPLAN_TOKEN", "env-token");

        ClientConfig fromFlags =
                ClientConfig.resolve(flags("http://flag", "flag-token", "flag-plan", "flag-agent"), env, file);
        assertThat(fromFlags.url()).isEqualTo("http://flag");
        assertThat(fromFlags.token()).isEqualTo("flag-token");
        assertThat(fromFlags.plan()).isEqualTo("flag-plan");
        assertThat(fromFlags.agent()).isEqualTo("flag-agent");

        ClientConfig fromEnv = ClientConfig.resolve(flags(null, null, null, null), env, file);
        assertThat(fromEnv.url()).isEqualTo("http://env");
        assertThat(fromEnv.token()).isEqualTo("env-token");
        assertThat(fromEnv.agent()).isEqualTo("file-agent");
        assertThat(fromEnv.plan()).isEqualTo("file-plan");

        ClientConfig fromFile = ClientConfig.resolve(flags(null, null, null, null), Map.of(), file);
        assertThat(fromFile.url()).isEqualTo("http://file");
        assertThat(fromFile.token()).isEqualTo("file-token");
    }

    @Test
    void blankValuesCountAsUnset() throws IOException {
        Path file = configFile("url: http://file\n");
        ClientConfig config = ClientConfig.resolve(flags("  ", null, null, null), Map.of("TASKPLAN_URL", ""), file);

        assertThat(config.url()).isEqualTo("http://file");
    }

    @Test
    void masksTheTokenAndKeepsTheRest() {
        ClientConfig config = new ClientConfig("http://s", "secret-token", "a", "p", dir);

        ClientConfig masked = config.masked();
        assertThat(masked.token()).isEqualTo("****");
        assertThat(masked.url()).isEqualTo("http://s");
        assertThat(config.token()).isEqualTo("secret-token");
        assertThat(new ClientConfig("http://s", null, null, null, dir).masked().token())
                .isNull();
    }

    @Test
    void parsesFlatYamlWithCommentsQuotesAndUnknownKeys() {
        Map<String, String> values = ConfigFile.parse(List.of(
                "# taskplan client settings",
                "",
                "url: \"http://host:9000\"   ",
                "token: 'abc # not a comment'",
                "agent: bot # trailing comment",
                "plan: proj",
                "unknown: kept-but-ignored",
                "empty:"));

        assertThat(values)
                .containsEntry("url", "http://host:9000")
                .containsEntry("token", "abc # not a comment")
                .containsEntry("agent", "bot")
                .containsEntry("plan", "proj")
                .containsEntry("unknown", "kept-but-ignored")
                .doesNotContainKey("empty");
    }

    @Test
    void indentedLinesAreSkippedAsNestedBlocks() {
        Map<String, String> values =
                ConfigFile.parse(List.of("profiles:", "  dev:", "    url: http://dev", "url: http://top"));

        // An empty value (profiles:) is dropped, and the indented profile lines are skipped.
        assertThat(values).containsOnly(Map.entry("url", "http://top"));
    }

    @Test
    void lineWithoutColonIsAnError() {
        assertThatThrownBy(() -> ConfigFile.parse(List.of("url: ok", "garbage")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("line 2");
    }

    @Test
    void defaultPathFollowsXdgThenHome() {
        assertThat(ConfigFile.defaultPath(Map.of("XDG_CONFIG_HOME", "/xdg"), "/home/u"))
                .isEqualTo(Path.of("/xdg/taskplan/config.yaml"));
        assertThat(ConfigFile.defaultPath(Map.of(), "/home/u"))
                .isEqualTo(Path.of("/home/u/.config/taskplan/config.yaml"));
    }
}
