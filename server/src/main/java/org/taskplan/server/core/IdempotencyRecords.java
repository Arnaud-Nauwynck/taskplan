package org.taskplan.server.core;

import java.util.Optional;

/**
 * The creates remembered by their {@code Idempotency-Key} (PRD-technical.md, Ids), scoped by principal. {@link
 * IdempotencyCache} keeps them in one instance; the PostgreSQL backend shares them between instances.
 */
public interface IdempotencyRecords {

    /**
     * Reserves a key for one create, waiting while another request holds it. Close the reservation when the request is done;
     * closing without {@link Reservation#record} frees the key again.
     */
    Reservation reserve(String principal, String key);

    /** A key held by one request. */
    interface Reservation extends AutoCloseable {

        /** The create already remembered under the key, which the request replays instead of creating. */
        Optional<IdempotencyCache.Entry> first();

        /** Remembers the result of the request's create. */
        void record(String fingerprint, Resource resource);

        @Override
        void close();
    }
}
