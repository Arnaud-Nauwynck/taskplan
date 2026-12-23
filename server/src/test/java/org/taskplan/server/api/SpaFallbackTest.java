package org.taskplan.server.api;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.resttestclient.autoconfigure.AutoConfigureRestTestClient;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.client.RestTestClient;
import org.taskplan.server.TestDataDir;

@SpringBootTest(webEnvironment = WebEnvironment.RANDOM_PORT)
@AutoConfigureRestTestClient
class SpaFallbackTest {

    @DynamicPropertySource
    static void dataDir(DynamicPropertyRegistry registry) {
        TestDataDir.register(registry);
    }

    @Autowired
    RestTestClient http;

    @Test
    void deepLinkIsServedByTheSpa() {
        http.get().uri("/tasks/x").exchange().expectStatus().isOk();
    }

    @Test
    void rootIsServedByTheSpa() {
        http.get().uri("/").exchange().expectStatus().isOk();
    }

    @Test
    void unknownApiPathIsNotFallenBack() {
        http.get()
                .uri("/api/v1/unknown")
                .headers(headers -> headers.setBearerAuth(TestDataDir.ADMIN_TOKEN))
                .exchange()
                .expectStatus()
                .isNotFound();
    }

    @Test
    void apiPathsStillReachControllers() {
        http.get()
                .uri("/api/v1/info")
                .headers(headers -> headers.setBearerAuth(TestDataDir.ADMIN_TOKEN))
                .exchange()
                .expectStatus()
                .isOk();
    }

    @Test
    void missingStaticFileIsNotFallenBack() {
        http.get().uri("/assets/missing.js").exchange().expectStatus().isNotFound();
    }

    @Test
    void clientRouteClassification() {
        assertThat(SpaFallbackResourceResolver.isClientRoute("tasks/x")).isTrue();
        assertThat(SpaFallbackResourceResolver.isClientRoute("/tasks/x")).isTrue();
        assertThat(SpaFallbackResourceResolver.isClientRoute("")).isTrue();
        assertThat(SpaFallbackResourceResolver.isClientRoute("apiary")).isTrue();
        assertThat(SpaFallbackResourceResolver.isClientRoute("api/v1/plans")).isFalse();
        assertThat(SpaFallbackResourceResolver.isClientRoute("api")).isFalse();
        assertThat(SpaFallbackResourceResolver.isClientRoute("actuator/health")).isFalse();
        assertThat(SpaFallbackResourceResolver.isClientRoute("mcp")).isFalse();
        assertThat(SpaFallbackResourceResolver.isClientRoute("assets/app.js")).isFalse();
    }
}
