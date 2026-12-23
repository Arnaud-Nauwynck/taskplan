package org.taskplan.server;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;
import java.time.ZoneId;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.resttestclient.autoconfigure.AutoConfigureRestTestClient;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.client.RestTestClient;
import org.taskplan.server.core.ResourceStore;
import org.taskplan.server.store.file.FileResourceStore;

@SpringBootTest(webEnvironment = WebEnvironment.RANDOM_PORT)
@AutoConfigureRestTestClient
class TaskplanServerTest {

    @DynamicPropertySource
    static void dataDir(DynamicPropertyRegistry registry) {
        TestDataDir.register(registry);
    }

    @Autowired
    RestTestClient http;

    @Autowired
    TaskplanProperties properties;

    @Autowired
    ResourceStore store;

    @Test
    void healthIsUp() {
        http.get()
                .uri("/actuator/health")
                .exchange()
                .expectStatus()
                .isOk()
                .expectBody()
                .jsonPath("$.status")
                .isEqualTo("UP");
    }

    @Test
    void defaultsAreBound() {
        assertThat(properties.ids().timezone()).isEqualTo(ZoneId.of("UTC"));
    }

    @Test
    void resourceStoreIsTheFileBackendInTheTestDataDir() {
        assertThat(store).isInstanceOf(FileResourceStore.class);
        Path dataDir = properties.dataDir().toAbsolutePath().normalize();
        assertThat(dataDir)
                .startsWith(Path.of(System.getProperty("java.io.tmpdir"))
                        .toAbsolutePath()
                        .normalize());
        assertThat(dataDir.resolve("log")).isDirectory();
    }
}
