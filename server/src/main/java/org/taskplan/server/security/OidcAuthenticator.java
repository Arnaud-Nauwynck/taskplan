package org.taskplan.server.security;

import java.time.Instant;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.security.oauth2.core.DelegatingOAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2TokenValidator;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtClaimNames;
import org.springframework.security.oauth2.jwt.JwtClaimValidator;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtException;
import org.springframework.security.oauth2.jwt.JwtValidators;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.taskplan.server.TaskplanProperties;

/**
 * Turns an OpenID Connect access token into a user {@link Principal} (PRD.md, Identity).
 *
 * <p>The token is a JWT signed by the issuer. Its signature is checked against the issuer's JWKS, which the decoder fetches
 * from the discovery document and refreshes when a token names an unknown key id, so rotated keys work without a restart.
 * Expiry, not-before, issuer and audience are checked too. The user name comes from the username claim, or from {@code sub}
 * when that claim is absent; the groups come from the groups claim.
 *
 * <p>The user name {@link Authorizer#BREAK_GLASS_ADMIN} belongs to the bootstrap token alone: a token that resolves to it is
 * refused, since the identity provider must not be able to name the break-glass principal.
 */
public final class OidcAuthenticator {

    private static final Logger LOG = LoggerFactory.getLogger(OidcAuthenticator.class);

    private final JwtDecoder decoder;
    private final String usernameClaim;
    private final String groupsClaim;

    OidcAuthenticator(JwtDecoder decoder, TaskplanProperties.Oidc settings) {
        this.decoder = decoder;
        this.usernameClaim = settings.usernameClaim();
        this.groupsClaim = settings.groupsClaim();
    }

    /**
     * An authenticator that discovers the issuer's keys from {@code settings.issuerUri()}. The discovery document is read
     * here, so an unreachable issuer fails at startup.
     */
    public static OidcAuthenticator fromSettings(TaskplanProperties.Oidc settings) {
        NimbusJwtDecoder decoder =
                NimbusJwtDecoder.withIssuerLocation(settings.issuerUri()).build();
        decoder.setJwtValidator(validator(settings.issuerUri(), settings.audience()));
        return new OidcAuthenticator(decoder, settings);
    }

    /**
     * The checks every access token must pass: the default JWT checks (expiry, not-before, issuer) and the audience. A token
     * whose {@code aud} claim does not contain {@code audience} is rejected.
     */
    static OAuth2TokenValidator<Jwt> validator(String issuer, String audience) {
        return new DelegatingOAuth2TokenValidator<>(
                JwtValidators.createDefaultWithIssuer(issuer),
                new JwtClaimValidator<List<String>>(JwtClaimNames.AUD, aud -> aud != null && aud.contains(audience)));
    }

    /**
     * The user the token names, or empty when the token is invalid or names no user. Invalid tokens are not errors here: the
     * caller then answers 401 like any unknown token.
     */
    public Optional<Principal> authenticate(String token) {
        return resolve(token).map(Credential::principal);
    }

    /** As {@link #authenticate}, also giving when the access token expires. */
    public Optional<Credential> resolve(String token) {
        Jwt jwt;
        try {
            jwt = decoder.decode(token);
        } catch (JwtException e) {
            return Optional.empty();
        }
        Instant expires = jwt.getExpiresAt();
        return toPrincipal(jwt).map(principal -> new Credential(principal, expires));
    }

    Optional<Principal> toPrincipal(Jwt jwt) {
        String name = stringClaim(jwt, usernameClaim)
                .or(() -> stringClaim(jwt, JwtClaimNames.SUB))
                .orElse(null);
        if (name == null) {
            return Optional.empty();
        }
        if (Authorizer.BREAK_GLASS_ADMIN.equals(name)) {
            LOG.warn(
                    "refused an access token of subject {}: the user name '{}' is reserved for the bootstrap admin",
                    jwt.getSubject(),
                    name);
            return Optional.empty();
        }
        return Optional.of(new Principal(Principal.PrincipalKind.USER, name, groups(jwt)));
    }

    private Set<String> groups(Jwt jwt) {
        Object claim = jwt.getClaim(groupsClaim);
        Set<String> groups = new LinkedHashSet<>();
        if (claim instanceof Collection<?> values) {
            for (Object value : values) {
                if (value != null && !value.toString().isBlank()) {
                    groups.add(value.toString());
                }
            }
        } else if (claim instanceof String single && !single.isBlank()) {
            groups.add(single);
        }
        return groups;
    }

    private static Optional<String> stringClaim(Jwt jwt, String claim) {
        Object value = jwt.getClaim(claim);
        if (value instanceof String text && !text.isBlank()) {
            return Optional.of(text);
        }
        return Optional.empty();
    }
}
