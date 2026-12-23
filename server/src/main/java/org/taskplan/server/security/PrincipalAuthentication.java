package org.taskplan.server.security;

import java.util.List;
import org.springframework.security.authentication.AbstractAuthenticationToken;

/** The Spring Security authentication of a request whose bearer token resolved to a {@link Principal}. */
final class PrincipalAuthentication extends AbstractAuthenticationToken {

    private final Principal principal;

    PrincipalAuthentication(Principal principal) {
        super(List.of());
        this.principal = principal;
        setAuthenticated(true);
    }

    @Override
    public Object getCredentials() {
        return null;
    }

    @Override
    public Principal getPrincipal() {
        return principal;
    }
}
