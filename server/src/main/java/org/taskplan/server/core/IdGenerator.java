package org.taskplan.server.core;

import java.time.Clock;
import java.time.LocalDate;
import java.time.ZoneId;

/**
 * Issues day-based ids {@code yyyy-mm-dd:N} (PRD.md, Id scheme). One server-wide counter per day serves every plan and
 * every day-id type, so ids are globally unique. The day boundary is taken in the configured server timezone; clients
 * never compute ids. Counters live in the store, so they survive restarts once the store is durable.
 */
public final class IdGenerator {

    private final ResourceStore store;
    private final Clock clock;
    private final ZoneId zone;

    /**
     * @param store the store whose atomic per-day counter issues the numbers
     * @param clock source of the current time
     * @param zone the server timezone whose date is the day part of ids
     */
    public IdGenerator(ResourceStore store, Clock clock, ZoneId zone) {
        this.store = store;
        this.clock = clock;
        this.zone = zone;
    }

    /** The server's current day in the configured timezone. */
    public LocalDate today() {
        return LocalDate.now(clock.withZone(zone));
    }

    /** The next id for today, e.g. {@code 2026-12-19:1}. */
    public String nextId() {
        return store.nextDayId(today());
    }

    /** The configured timezone. */
    public ZoneId zone() {
        return zone;
    }
}
