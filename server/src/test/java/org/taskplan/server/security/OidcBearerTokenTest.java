package org.taskplan.server.security;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.resttestclient.autoconfigure.AutoConfigureRestTestClient;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.client.RestTestClient;
import org.taskplan.server.TestDataDir;

/**
 * OpenID Connect through the real filter chain: the public UI client settings in {@code /info}, and bearer tokens of the
 * issuer accepted or refused on the API.
 */
@SpringBootTest(webEnvironment = WebEnvironment.RANDOM_PORT)
@AutoConfigureRestTestClient
class OidcBearerTokenTest {

    private static final MockIssuer ISSUER = startIssuer();

    private static MockIssuer startIssuer() {
        try {
            return new MockIssuer();
        } catch (IOException e) {
            throw new IllegalStateException("cannot start the mock issuer", e);
        }
    }

    @DynamicPropertySource
    static void settings(DynamicPropertyRegistry registry) {
        TestDataDir.register(registry);
        registry.add("taskplan.oidc.issuer-uri", ISSUER::issuer);
        registry.add("taskplan.oidc.audience", () -> MockIssuer.AUDIENCE);
        registry.add("taskplan.oidc.client-id", () -> "taskplan-ui");
    }

    @Autowired
    RestTestClient http;

    @Test
    void infoExposesTheUiOidcClientToAuthenticatedCallers() {
        http.get()
                .uri("/api/v1/info")
                .headers(headers -> headers.setBearerAuth(TestDataDir.ADMIN_TOKEN))
                .exchange()
                .expectStatus()
                .isOk()
                .expectBody()
                .jsonPath("$.oidc.issuer")
                .isEqualTo(ISSUER.issuer())
                .jsonPath("$.oidc.clientId")
                .isEqualTo("taskplan-ui");
    }

    @Test
    void oidcClientSettingsArePublicBeforeLogin() {
        http.get()
                .uri("/api/v1/oidc")
                .exchange()
                .expectStatus()
                .isOk()
                .expectBody()
                .jsonPath("$.issuer")
                .isEqualTo(ISSUER.issuer())
                .jsonPath("$.clientId")
                .isEqualTo("taskplan-ui");
    }

    @Test
    void validUserTokenIsAccepted() {
        String token =
                ISSUER.token(Map.of("sub", "s1", "preferred_username", "alice", "groups", java.util.List.of("dev")));

        http.get()
                .uri("/api/v1/plans")
                .headers(headers -> headers.setBearerAuth(token))
                .exchange()
                .expectStatus()
                .value(status -> assertThat(status).isNotEqualTo(401));
    }

    @Test
    void expiredTokenIsRefusedWith401() {
        String token = ISSUER.expiredToken(Map.of("sub", "s1", "preferred_username", "alice"));

        http.get()
                .uri("/api/v1/plans")
                .headers(headers -> headers.setBearerAuth(token))
                .exchange()
                .expectStatus()
                .isUnauthorized()
                .expectHeader()
                .valueEquals("WWW-Authenticate", "Bearer");
    }

    @Test
    void userNamedAdminGetsNoRights() {
        for (Map<String, Object> claims : java.util.List.of(
                Map.<String, Object>of("sub", "s1", "preferred_username", "admin"),
                Map.<String, Object>of("sub", "s1", "preferred_username", "admin", "groups", java.util.List.of("dev")),
                // no username claim: the subject is the name
                Map.<String, Object>of("sub", "admin"))) {
            String token = ISSUER.token(claims);

            http.get()
                    .uri("/api/v1/plans/root/role-binding")
                    .headers(headers -> headers.setBearerAuth(token))
                    .exchange()
                    .expectStatus()
                    .isUnauthorized();
        }
    }

    @Test
    void bootstrapTokenStillAuthenticatesAlongsideOidc() {
        http.get()
                .uri("/api/v1/plans")
                .headers(headers -> headers.setBearerAuth(TestDataDir.ADMIN_TOKEN))
                .exchange()
                .expectStatus()
                .value(status -> assertThat(status).isNotEqualTo(401));
    }
}
