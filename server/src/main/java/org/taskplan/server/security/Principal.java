package org.taskplan.server.security;

import java.util.Objects;
import java.util.Set;

/**
 * Who makes a request (PRD.md, Identity). Its {@link #id()} is the principal string recorded as {@code createdBy},
 * {@code updatedBy} and in the audit log, such as {@code user:admin} or {@code system:scheduler}.
 *
 * @param kind principal type
 * @param name name within the kind, without the kind prefix
 * @param groups groups from the identity provider's group claim; empty when none
 * @param scope the narrowing of a scoped token (see {@link TokenScope}); null when the principal is not a scoped token
 * @param roles the roles an API key is restricted to: only bindings of these roles count; null when unrestricted, empty
 *     when no binding counts
 */
public record Principal(PrincipalKind kind, String name, Set<String> groups, TokenScope scope, Set<String> roles) {

    public Principal {
        Objects.requireNonNull(kind, "kind");
        if (name == null || name.isBlank()) {
            throw new IllegalArgumentException("principal name must not be blank");
        }
        groups = Set.copyOf(groups == null ? Set.of() : groups);
        roles = roles == null ? null : Set.copyOf(roles);
    }

    /** A principal with no role restriction. */
    public Principal(PrincipalKind kind, String name, Set<String> groups, TokenScope scope) {
        this(kind, name, groups, scope, null);
    }

    /** A principal that is not a scoped token. */
    public Principal(PrincipalKind kind, String name, Set<String> groups) {
        this(kind, name, groups, null);
    }

    /**
     * The principal the scope narrows: the same kind, name, groups and role restriction, without the scope. Bindings and
     * break-glass are decided on it, so a token is judged against the rights of the credential it was issued to.
     */
    public Principal subject() {
        return scope == null ? this : new Principal(kind, name, groups, null, roles);
    }

    /** A human user without groups. */
    public static Principal user(String name) {
        return new Principal(PrincipalKind.USER, name, Set.of());
    }

    /**
     * An internal system principal, such as {@code system:scheduler}. Only in-process code may hold one: no token resolves
     * to a system principal.
     */
    public static Principal system(String name) {
        return new Principal(PrincipalKind.SYSTEM, name, Set.of());
    }

    /** The principal string: kind prefix, a colon, and the name. */
    public String id() {
        return kind.prefix() + ":" + name;
    }

    /** The principal types of PRD.md, Identity. */
    public enum PrincipalKind {
        USER("user"),
        GROUP("group"),
        SERVICE_ACCOUNT("service-account"),
        /** Internal, not usable from outside the process. */
        SYSTEM("system");

        private final String prefix;

        PrincipalKind(String prefix) {
            this.prefix = prefix;
        }

        /** The prefix of the principal string. */
        public String prefix() {
            return prefix;
        }
    }
}
