package org.taskplan.server.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class BootstrapAdminTokenTest {

    @TempDir
    Path dir;

    @Test
    void firstStartGeneratesAndPrintsATokenOnceAndStoresOnlyItsHash() throws IOException {
        Path file = dir.resolve(SecurityConfiguration.BOOTSTRAP_FILE);
        ByteArrayOutputStream printed = new ByteArrayOutputStream();

        BootstrapAdminToken token = BootstrapAdminToken.initialise(file, null, new PrintStream(printed, true));

        String output = printed.toString(StandardCharsets.UTF_8);
        String plain = output.substring(output.lastIndexOf(' ') + 1).strip();
        assertThat(plain).startsWith(BootstrapAdminToken.PREFIX);
        assertThat(token.matches(plain)).isTrue();
        assertThat(token.matches(plain + "x")).isFalse();
        assertThat(token.matches("")).isFalse();
        String stored = Files.readString(file, StandardCharsets.UTF_8);
        assertThat(stored).doesNotContain(plain);
    }

    @Test
    void laterStartsKeepTheStoredHashAndPrintNothing() throws IOException {
        Path file = dir.resolve(SecurityConfiguration.BOOTSTRAP_FILE);
        ByteArrayOutputStream first = new ByteArrayOutputStream();
        BootstrapAdminToken.initialise(file, null, new PrintStream(first, true));
        String plain = first.toString(StandardCharsets.UTF_8);
        plain = plain.substring(plain.lastIndexOf(' ') + 1).strip();

        ByteArrayOutputStream second = new ByteArrayOutputStream();
        BootstrapAdminToken restarted = BootstrapAdminToken.initialise(file, null, new PrintStream(second, true));

        assertThat(second.toString(StandardCharsets.UTF_8)).isEmpty();
        assertThat(restarted.matches(plain)).isTrue();
    }

    @Test
    void configuredTokenReplacesTheStoredOneAndIsNotPrinted() throws IOException {
        Path file = dir.resolve(SecurityConfiguration.BOOTSTRAP_FILE);
        ByteArrayOutputStream printed = new ByteArrayOutputStream();

        BootstrapAdminToken token = BootstrapAdminToken.initialise(file, "tp_fixed", new PrintStream(printed, true));

        assertThat(printed.toString(StandardCharsets.UTF_8)).isEmpty();
        assertThat(token.matches("tp_fixed")).isTrue();
        assertThat(Files.readString(file, StandardCharsets.UTF_8)).doesNotContain("tp_fixed");
    }

    @Test
    void devModeNeedsALoopbackAddress() {
        assertThatThrownBy(() -> SecurityConfiguration.checkDevMode(true, null))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("loopback");
        assertThatThrownBy(() -> SecurityConfiguration.checkDevMode(true, "0.0.0.0"))
                .isInstanceOf(IllegalStateException.class);
        SecurityConfiguration.checkDevMode(true, "127.0.0.1");
        SecurityConfiguration.checkDevMode(true, "localhost");
        SecurityConfiguration.checkDevMode(false, "0.0.0.0");
    }
}
