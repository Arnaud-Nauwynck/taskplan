package org.taskplan.server.core;

/**
 * Who is writing and why, bound for the duration of a request so the store can audit the write. Writes made without a
 * context (the server's own: bootstrap, reaper) are audited from the resource's principals.
 *
 * @param actor principal the write is attributed to
 * @param verb create, replace, patch or delete, as requested; null derives it from the change
 * @param requestId correlation id of the request
 * @param impersonatedBy the authenticated principal when {@code actor} is impersonated ({@code Taskplan-As}); else null
 */
public record WriteContext(String actor, String verb, String requestId, String impersonatedBy) {

    /** The context of the current request, when there is one. */
    public static final ScopedValue<WriteContext> CURRENT = ScopedValue.newInstance();

    /** A write attributed to the principal that made it. */
    public WriteContext(String actor, String verb, String requestId) {
        this(actor, verb, requestId, null);
    }
}
