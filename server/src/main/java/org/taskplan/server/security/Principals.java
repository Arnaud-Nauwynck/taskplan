package org.taskplan.server.security;

import java.util.Optional;
import java.util.function.Supplier;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;

/** The principal of the request in progress. */
public final class Principals {

    private Principals() {}

    /**
     * Runs {@code action} as {@code principal} on the calling thread, so the in-process code path authorises exactly as a
     * request by that principal would. The previous security context is restored afterwards.
     */
    public static <T> T runAs(Principal principal, Supplier<T> action) {
        SecurityContext previous = SecurityContextHolder.getContext();
        SecurityContext context = SecurityContextHolder.createEmptyContext();
        context.setAuthentication(new PrincipalAuthentication(principal));
        SecurityContextHolder.setContext(context);
        try {
            return action.get();
        } finally {
            SecurityContextHolder.setContext(previous);
        }
    }

    /** The principal the current request authenticated as; empty outside an authenticated request. */
    public static Optional<Principal> current() {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication instanceof PrincipalAuthentication principal && principal.isAuthenticated()) {
            return Optional.of(principal.getPrincipal());
        }
        return Optional.empty();
    }
}
