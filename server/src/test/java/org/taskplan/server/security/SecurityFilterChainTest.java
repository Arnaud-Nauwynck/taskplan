package org.taskplan.server.security;

import static org.assertj.core.api.Assertions.assertThat;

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

/** The bearer token chain on REST and watch, the 401 problem document, and the principal of writes. */
@SpringBootTest(webEnvironment = WebEnvironment.RANDOM_PORT)
@AutoConfigureRestTestClient
class SecurityFilterChainTest {

    @DynamicPropertySource
    static void dataDir(DynamicPropertyRegistry registry) {
        TestDataDir.register(registry);
    }

    @Autowired
    RestTestClient http;

    @Test
    void apiRequestWithoutTokenIsRejectedWithProblemDocument() {
        http.get()
                .uri("/api/v1/info")
                .exchange()
                .expectStatus()
                .isUnauthorized()
                .expectHeader()
                .valueEquals("WWW-Authenticate", "Bearer")
                .expectHeader()
                .contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON)
                .expectBody()
                .jsonPath("$.code")
                .isEqualTo("unauthorized")
                .jsonPath("$.status")
                .isEqualTo(401)
                .jsonPath("$.instance")
                .isEqualTo("/api/v1/info");
    }

    @Test
    void unknownTokenIsRejected() {
        http.get()
                .uri("/api/v1/info")
                .headers(headers -> headers.setBearerAuth("tp_not-the-token"))
                .exchange()
                .expectStatus()
                .isUnauthorized();
    }

    @Test
    void basicAuthorizationIsNotAccepted() {
        http.get()
                .uri("/api/v1/info")
                .headers(headers -> headers.setBasicAuth("admin", TestDataDir.ADMIN_TOKEN))
                .exchange()
                .expectStatus()
                .isUnauthorized();
    }

    @Test
    void bootstrapTokenAuthenticatesAsAdmin() {
        http.get()
                .uri("/api/v1/info")
                .headers(headers -> headers.setBearerAuth(TestDataDir.ADMIN_TOKEN))
                .exchange()
                .expectStatus()
                .isOk();
    }

    @Test
    void watchAndMcpPathsNeedTheSameToken() {
        http.get().uri("/api/v1/watch").exchange().expectStatus().isUnauthorized();
        http.get().uri("/mcp").exchange().expectStatus().isUnauthorized();
    }

    @Test
    void healthIsPublic() {
        http.get().uri("/actuator/health").exchange().expectStatus().isOk();
    }

    @Test
    void writesRecordTheAuthenticatedPrincipal() {
        http.post()
                .uri("/api/v1/plans")
                .contentType(MediaType.APPLICATION_JSON)
                .headers(headers -> headers.setBearerAuth(TestDataDir.ADMIN_TOKEN))
                .body("{\"id\":\"sec-authn\"}")
                .exchange()
                .expectStatus()
                .isCreated()
                .expectBody()
                .jsonPath("$.createdBy")
                .isEqualTo("user:admin")
                .jsonPath("$.updatedBy")
                .isEqualTo("user:admin");
    }

    @Test
    void externalCallersCannotPresentASystemPrincipal() {
        http.post()
                .uri("/api/v1/plans")
                .contentType(MediaType.APPLICATION_JSON)
                .headers(headers -> {
                    headers.setBearerAuth(TestDataDir.ADMIN_TOKEN);
                    headers.set("X-Taskplan-Principal", "system:scheduler");
                    headers.set("X-Forwarded-User", "system:scheduler");
                })
                .body("{\"id\":\"sec-no-system\"}")
                .exchange()
                .expectStatus()
                .isCreated()
                .expectBody()
                .jsonPath("$.createdBy")
                .isEqualTo("user:admin");
    }

    @Test
    void principalIdsCarryTheKindPrefix() {
        assertThat(Principal.user("admin").id()).isEqualTo("user:admin");
        assertThat(Principal.system("scheduler").id()).isEqualTo("system:scheduler");
        assertThat(Principals.current()).isEmpty();
    }
}
