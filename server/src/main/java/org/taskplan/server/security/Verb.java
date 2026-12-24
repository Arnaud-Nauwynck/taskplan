package org.taskplan.server.security;

import java.util.Arrays;
import java.util.Optional;

/**
 * The verbs a role rule may grant (PRD.md, Roles and role bindings). The wire name is what roles store and the API shows.
 */
public enum Verb {
    GET("get"),
    LIST("list"),
    WATCH("watch"),
    CREATE("create"),
    UPDATE("update"),
    PATCH("patch"),
    DELETE("delete"),
    /** Writing {@code preprompt}, {@code contextCommands} and {@code shellCommand} on tasks. */
    SET_PRIVILEGED_FIELDS("set-privileged-fields"),
    /** Setting {@code task.workspace} (scheduler). */
    BIND("bind"),
    /** Writing role, role-binding, service-account, api-key and admission-hook resources. */
    MANAGE_SECURITY("manage-security"),
    /** Sending {@code Taskplan-As}: on every type, any principal; on {@code comment} only, the agent of an own taskrun. */
    IMPERSONATE("impersonate"),
    /** Creating the leader lease of an operator ({@code operator.<name>}), for external operators. */
    LEAD_OPERATOR("lead-operator");

    /** The wildcard that matches every verb (or every type) in a rule. */
    public static final String WILDCARD = "*";

    private final String wire;

    Verb(String wire) {
        this.wire = wire;
    }

    /** The name used in roles and in the API, such as {@code set-privileged-fields}. */
    public String wire() {
        return wire;
    }

    /** The verb with the given wire name, when there is one. */
    public static Optional<Verb> fromWire(String name) {
        return Arrays.stream(values()).filter(verb -> verb.wire.equals(name)).findFirst();
    }

    /** Whether {@code name} is a verb a rule may name: a wire name or the wildcard. */
    public static boolean isKnown(String name) {
        return WILDCARD.equals(name) || fromWire(name).isPresent();
    }

    /** Whether this verb changes a resource (the write verbs of the admission chain). */
    public boolean isWrite() {
        return this == CREATE || this == UPDATE || this == PATCH || this == DELETE;
    }
}
