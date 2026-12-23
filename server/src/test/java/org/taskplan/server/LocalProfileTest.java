package org.taskplan.server;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.PropertySource;
import org.springframework.core.io.ClassPathResource;

/**
 * The {@code local} profile written by {@code taskplan server --local}: loopback binding and the file backend under the XDG
 * data directory. Read from the file, not from a started context, so the test never writes to the real data directory.
 */
class LocalProfileTest {

    @Test
    void localProfileBindsLoopbackAndUsesTheXdgDataDirectory() throws IOException {
        List<PropertySource<?>> sources = new YamlPropertySourceLoader()
                .load("application-local", new ClassPathResource("application-local.yaml"));
        PropertySource<?> local = sources.getFirst();

        assertThat(local.getProperty("server.address")).isEqualTo("127.0.0.1");
        assertThat(local.getProperty("taskplan.data-dir"))
                .isEqualTo("${XDG_DATA_HOME:${user.home}/.local/share}/taskplan");
    }
}
