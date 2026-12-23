package org.taskplan.server.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.taskplan.server.TaskplanProperties;

class OidcAuthenticatorTest {

    private MockIssuer issuer;

    @BeforeEach
    void startIssuer() throws Exception {
        issuer = new MockIssuer();
    }

    @AfterEach
    void stopIssuer() {
        issuer.close();
    }

    private static TaskplanProperties.Oidc settings(String issuerUri) {
        return new TaskplanProperties.Oidc(
                issuerUri, MockIssuer.AUDIENCE, "taskplan-ui", "groups", "preferred_username");
    }

    /** An authenticator whose keys come from the mock issuer's public key, skipping discovery. */
    private OidcAuthenticator authenticatorWithPublicKey() {
        NimbusJwtDecoder decoder =
                NimbusJwtDecoder.withPublicKey(issuer.publicKey()).build();
        decoder.setJwtValidator(OidcAuthenticator.validator(issuer.issuer(), MockIssuer.AUDIENCE));
        return new OidcAuthenticator(decoder, settings(issuer.issuer()));
    }

    @Test
    void validTokenAuthenticatesUserWithGroups() {
        String token = issuer.token(Map.of(
                "sub", "8f3c-uuid",
                "preferred_username", "alice",
                "groups", List.of("taskplan-admins", "dev")));

        assertThat(authenticatorWithPublicKey().authenticate(token)).hasValueSatisfying(principal -> {
            assertThat(principal.kind()).isEqualTo(Principal.PrincipalKind.USER);
            assertThat(principal.name()).isEqualTo("alice");
            assertThat(principal.id()).isEqualTo("user:alice");
            assertThat(principal.groups()).containsExactlyInAnyOrder("taskplan-admins", "dev");
        });
    }

    @Test
    void groupClaimMayBeASingleString() {
        String token = issuer.token(Map.of("sub", "s1", "preferred_username", "bob", "groups", "ops"));

        assertThat(authenticatorWithPublicKey().authenticate(token))
                .hasValueSatisfying(principal -> assertThat(principal.groups()).containsExactly("ops"));
    }

    @Test
    void tokenWithoutGroupsHasNoGroups() {
        String token = issuer.token(Map.of("sub", "s1", "preferred_username", "carol"));

        assertThat(authenticatorWithPublicKey().authenticate(token))
                .hasValueSatisfying(principal -> assertThat(principal.groups()).isEmpty());
    }

    @Test
    void userNameFallsBackToSubjectWhenUsernameClaimIsAbsent() {
        String token = issuer.token(Map.of("sub", "subject-123"));

        assertThat(authenticatorWithPublicKey().authenticate(token))
                .hasValueSatisfying(principal -> assertThat(principal.name()).isEqualTo("subject-123"));
    }

    @Test
    void configuredClaimNamesAreUsed() {
        NimbusJwtDecoder decoder =
                NimbusJwtDecoder.withPublicKey(issuer.publicKey()).build();
        decoder.setJwtValidator(OidcAuthenticator.validator(issuer.issuer(), MockIssuer.AUDIENCE));
        var settings = new TaskplanProperties.Oidc(issuer.issuer(), MockIssuer.AUDIENCE, null, "roles", "email");
        var authenticator = new OidcAuthenticator(decoder, settings);
        String token = issuer.token(
                Map.of("sub", "s1", "preferred_username", "ignored", "email", "dana", "roles", List.of("reader")));

        assertThat(authenticator.authenticate(token)).hasValueSatisfying(principal -> {
            assertThat(principal.name()).isEqualTo("dana");
            assertThat(principal.groups()).containsExactly("reader");
        });
    }

    @Test
    void userNameReservedForTheBootstrapAdminIsRefused() {
        String claimed = issuer.token(Map.of("sub", "s1", "preferred_username", "admin"));
        String subject = issuer.token(Map.of("sub", "admin"));

        assertThat(authenticatorWithPublicKey().authenticate(claimed)).isEmpty();
        assertThat(authenticatorWithPublicKey().authenticate(subject)).isEmpty();
    }

    @Test
    void expiredTokenIsRejected() {
        String token = issuer.expiredToken(Map.of("sub", "s1", "preferred_username", "alice"));

        assertThat(authenticatorWithPublicKey().authenticate(token)).isEmpty();
    }

    @Test
    void wrongAudienceIsRejected() {
        NimbusJwtDecoder decoder =
                NimbusJwtDecoder.withPublicKey(issuer.publicKey()).build();
        decoder.setJwtValidator(OidcAuthenticator.validator(issuer.issuer(), "some-other-api"));
        var authenticator = new OidcAuthenticator(decoder, settings(issuer.issuer()));
        String token = issuer.token(Map.of("sub", "s1", "preferred_username", "alice"));

        assertThat(authenticator.authenticate(token)).isEmpty();
    }

    @Test
    void wrongIssuerIsRejected() {
        NimbusJwtDecoder decoder =
                NimbusJwtDecoder.withPublicKey(issuer.publicKey()).build();
        decoder.setJwtValidator(OidcAuthenticator.validator("https://other-issuer.example", MockIssuer.AUDIENCE));
        var authenticator = new OidcAuthenticator(decoder, settings(issuer.issuer()));
        String token = issuer.token(Map.of("sub", "s1", "preferred_username", "alice"));

        assertThat(authenticator.authenticate(token)).isEmpty();
    }

    @Test
    void tokenSignedByAnotherKeyIsRejected() {
        String token = issuer.tokenFromUnknownKey(Map.of("sub", "s1", "preferred_username", "mallory"));

        assertThat(authenticatorWithPublicKey().authenticate(token)).isEmpty();
    }

    @Test
    void garbageIsRejected() {
        assertThat(authenticatorWithPublicKey().authenticate("not-a-jwt")).isEmpty();
    }

    @Test
    void discoveredIssuerValidatesTokensAndFollowsKeyRotation() {
        OidcAuthenticator authenticator = OidcAuthenticator.fromSettings(settings(issuer.issuer()));
        String before = issuer.token(Map.of("sub", "s1", "preferred_username", "alice"));
        assertThat(authenticator.authenticate(before)).isPresent();

        issuer.rotate();
        String after = issuer.token(Map.of("sub", "s1", "preferred_username", "alice"));
        assertThat(authenticator.authenticate(after)).isPresent();
        assertThat(authenticator.authenticate(before))
                .as("the old key is no longer published")
                .isEmpty();
    }

    @Test
    void enabledIssuerRequiresAudience() {
        assertThatThrownBy(
                        () -> new TaskplanProperties.Oidc(issuer.issuer(), " ", null, "groups", "preferred_username"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("taskplan.oidc.audience");
    }

    @Test
    void unsetIssuerDisablesOidc() {
        assertThat(new TaskplanProperties.Oidc(null, null, null, "groups", "preferred_username").enabled())
                .isFalse();
    }
}
