package org.taskplan.server.core;

/**
 * Who is writing and why, bound for the duration of a request so the store can audit the write. Writes made without a
 * context (the server's own: bootstrap, reaper) are audited from the resource's principals.
 *
 * @param actor principal performing the write
 * @param verb create, replace, patch or delete, as requested; null derives it from the change
 * @param requestId correlation id of the request
 */
public record WriteContext(String actor, String verb, String requestId) {

    /** The context of the current request, when there is one. */
    public static final ScopedValue<WriteContext> CURRENT = ScopedValue.newInstance();
}
