package org.taskplan.server.api;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.LocalDate;
import java.time.ZoneOffset;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.resttestclient.autoconfigure.AutoConfigureRestTestClient;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.client.RestTestClient;
import org.taskplan.server.TestDataDir;
import org.taskplan.server.core.IdGenerator;
import org.taskplan.server.core.ResourceStore;

@SpringBootTest(webEnvironment = WebEnvironment.RANDOM_PORT)
@AutoConfigureRestTestClient
class InfoEndpointTest {

    @DynamicPropertySource
    static void dataDir(DynamicPropertyRegistry registry) {
        TestDataDir.register(registry);
    }

    @Autowired
    RestTestClient http;

    @Autowired
    IdGenerator ids;

    @Autowired
    ResourceStore store;

    @Test
    void infoReportsTimezoneTodayAndRevision() {
        http.get()
                .uri("/api/v1/info")
                .headers(headers -> headers.setBearerAuth(TestDataDir.ADMIN_TOKEN))
                .exchange()
                .expectStatus()
                .isOk()
                .expectBody()
                .jsonPath("$.timezone")
                .isEqualTo("UTC")
                .jsonPath("$.apiVersions[0]")
                .isEqualTo("v1")
                .jsonPath("$.revision")
                .isEqualTo(Math.toIntExact(store.currentRevision()))
                .jsonPath("$.version")
                .isNotEmpty()
                .jsonPath("$.today")
                .isEqualTo(LocalDate.now(ZoneOffset.UTC).toString());
    }

    @Test
    void oidcClientIsAbsentWithoutAnIssuer() {
        http.get().uri("/api/v1/oidc").exchange().expectStatus().isNotFound();
        http.get()
                .uri("/api/v1/info")
                .headers(headers -> headers.setBearerAuth(TestDataDir.ADMIN_TOKEN))
                .exchange()
                .expectStatus()
                .isOk()
                .expectBody()
                .jsonPath("$.oidc")
                .doesNotExist();
    }

    @Test
    void serverTimezoneIsTheDayBoundary() {
        assertThat(ids.zone()).isEqualTo(java.time.ZoneId.of("UTC"));
        assertThat(ids.today()).isEqualTo(LocalDate.now(ZoneOffset.UTC));
    }
}
