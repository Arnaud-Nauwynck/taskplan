package org.taskplan.server.security;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.resttestclient.autoconfigure.AutoConfigureRestTestClient;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.client.RestTestClient;
import org.taskplan.server.TestDataDir;

/** Dev mode on a loopback address: requests need no token and are recorded as {@code user:dev}. */
@SpringBootTest(
        webEnvironment = WebEnvironment.RANDOM_PORT,
        properties = {"taskplan.security.no-auth=true", "server.address=127.0.0.1"})
@AutoConfigureRestTestClient
class DevModeTest {

    @DynamicPropertySource
    static void dataDir(DynamicPropertyRegistry registry) {
        TestDataDir.register(registry);
    }

    @Autowired
    RestTestClient http;

    @Test
    void apiNeedsNoTokenAndWritesAreRecordedAsDev() {
        http.post()
                .uri("/api/v1/plans")
                .contentType(MediaType.APPLICATION_JSON)
                .body("{\"id\":\"dev-plan\"}")
                .exchange()
                .expectStatus()
                .isCreated()
                .expectBody()
                .jsonPath("$.createdBy")
                .isEqualTo("user:dev");
    }
}
