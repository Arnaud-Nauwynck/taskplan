package org.taskplan.server.security;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.Optional;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.filter.OncePerRequestFilter;
import org.taskplan.server.logging.RequestLogFilter;

/**
 * Authenticates the request from its {@code Authorization: Bearer} token. The same filter guards REST, watch and MCP, since
 * they share the security chain. A missing or unknown token leaves the request unauthenticated, so the chain answers 401.
 *
 * <p>No header can name a principal: a principal comes only from the token, and no token resolves to a system principal.
 * The end time of the credential, when it has one, is set as the request attribute {@link
 * ScopedTokens#CALLER_EXPIRES_ATTRIBUTE}, so the token endpoint can cap a token it issues at it.
 */
final class BearerTokenFilter extends OncePerRequestFilter {

    private static final String BEARER = "Bearer ";

    private final BootstrapAdminToken bootstrap;
    private final ScopedTokens scopedTokens;
    private final ApiKeys apiKeys;
    private final OidcAuthenticator oidc;
    private final Principal devPrincipal;

    /**
     * @param bootstrap the bootstrap admin token; null only when {@code devPrincipal} is given
     * @param scopedTokens validates the scoped JWTs the server signs; null only when {@code devPrincipal} is given
     * @param apiKeys resolves API keys of service accounts; null only when {@code devPrincipal} is given
     * @param oidc validates OpenID Connect access tokens of users; null when no issuer is configured
     * @param devPrincipal when not null, every request authenticates as this principal (dev mode, see {@code
     *     taskplan.security.no-auth})
     */
    BearerTokenFilter(
            BootstrapAdminToken bootstrap,
            ScopedTokens scopedTokens,
            ApiKeys apiKeys,
            OidcAuthenticator oidc,
            Principal devPrincipal) {
        this.bootstrap = bootstrap;
        this.scopedTokens = scopedTokens;
        this.apiKeys = apiKeys;
        this.oidc = oidc;
        this.devPrincipal = devPrincipal;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        Optional<Credential> credential =
                devPrincipal != null ? Optional.of(new Credential(devPrincipal, null)) : authenticate(request);
        if (credential.isPresent()) {
            SecurityContext context = SecurityContextHolder.createEmptyContext();
            context.setAuthentication(
                    new PrincipalAuthentication(credential.get().principal()));
            SecurityContextHolder.setContext(context);
            RequestLogFilter.putPrincipal(credential.get().principal().id());
            if (credential.get().expires() != null) {
                request.setAttribute(
                        ScopedTokens.CALLER_EXPIRES_ATTRIBUTE, credential.get().expires());
            }
        }
        chain.doFilter(request, response);
    }

    private Optional<Credential> authenticate(HttpServletRequest request) {
        String header = request.getHeader("Authorization");
        if (header == null || !header.regionMatches(true, 0, BEARER, 0, BEARER.length())) {
            return Optional.empty();
        }
        String token = header.substring(BEARER.length()).strip();
        if (token.isEmpty()) {
            return Optional.empty();
        }
        if (bootstrap != null && bootstrap.matches(token)) {
            return Optional.of(new Credential(Principal.user(Authorizer.BREAK_GLASS_ADMIN), null));
        }
        if (scopedTokens != null && token.indexOf('.') >= 0) {
            Optional<Credential> scoped = scopedTokens.resolve(token);
            if (scoped.isPresent()) {
                return scoped;
            }
        }
        if (apiKeys != null) {
            Optional<Credential> serviceAccount = apiKeys.resolve(token);
            if (serviceAccount.isPresent()) {
                return serviceAccount;
            }
        }
        if (oidc != null) {
            return oidc.resolve(token);
        }
        return Optional.empty();
    }
}
