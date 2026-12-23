package org.taskplan.server.store.pg;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.UUID;
import javax.sql.DataSource;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.taskplan.server.core.IdempotencyCache;
import org.taskplan.server.core.IdempotencyRecords;
import org.taskplan.server.core.Resource;
import org.taskplan.server.core.ResourceCodec;

/**
 * {@link IdempotencyRecords} in the {@code idempotency_record} table, shared by every instance.
 *
 * <p>A request reserves its key by inserting a row without a resource; others with the same key wait until the row holds the
 * result or is gone. No lock or connection is held while the create runs. A reservation left by an instance that died is
 * taken over after the pending timeout, so a create that runs longer than that may be repeated by a concurrent retry.
 */
public final class PgIdempotencyRecords implements IdempotencyRecords {

    /** How long a reservation without a result is honoured. */
    public static final Duration PENDING_TIMEOUT = Duration.ofMinutes(1);

    private static final long POLL_MILLIS = 50;

    private record Row(String fingerprint, String resource) {}

    private final JdbcClient jdbc;
    private final Clock clock;
    private final Duration ttl;
    private final Duration pendingTimeout;

    /** Records in {@code dataSource}, which must already be migrated. */
    public PgIdempotencyRecords(DataSource dataSource, Clock clock, Duration ttl, Duration pendingTimeout) {
        this.jdbc = JdbcClient.create(dataSource);
        this.clock = clock;
        this.ttl = ttl;
        this.pendingTimeout = pendingTimeout;
    }

    @Override
    public Reservation reserve(String principal, String key) {
        jdbc.sql("DELETE FROM idempotency_record WHERE recorded_at <= :expired")
                .param("expired", now().minus(ttl))
                .update();
        String owner = UUID.randomUUID().toString();
        while (true) {
            OffsetDateTime now = now();
            int reserved = jdbc.sql("INSERT INTO idempotency_record AS r (principal, key, owner, recorded_at)"
                            + " VALUES (:principal, :key, :owner, :now)"
                            + " ON CONFLICT (principal, key) DO UPDATE SET owner = excluded.owner,"
                            + " recorded_at = excluded.recorded_at"
                            + " WHERE r.resource IS NULL AND r.recorded_at <= :stale")
                    .param("principal", principal)
                    .param("key", key)
                    .param("owner", owner)
                    .param("now", now)
                    .param("stale", now.minus(pendingTimeout))
                    .update();
            if (reserved == 1) {
                return new Held(principal, key, owner, Optional.empty());
            }
            Optional<Row> row = jdbc.sql("SELECT fingerprint, resource FROM idempotency_record"
                            + " WHERE principal = :principal AND key = :key AND resource IS NOT NULL")
                    .param("principal", principal)
                    .param("key", key)
                    .query((result, index) -> new Row(result.getString(1), result.getString(2)))
                    .optional();
            if (row.isPresent()) {
                Resource resource = ResourceCodec.fromJson(row.get().resource().getBytes(StandardCharsets.UTF_8));
                return new Held(
                        principal,
                        key,
                        owner,
                        Optional.of(new IdempotencyCache.Entry(row.get().fingerprint(), resource)));
            }
            try {
                Thread.sleep(POLL_MILLIS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("interrupted while waiting for an idempotency key", e);
            }
        }
    }

    private OffsetDateTime now() {
        return clock.instant().atOffset(ZoneOffset.UTC);
    }

    private final class Held implements Reservation {

        private final String principal;
        private final String key;
        private final String owner;
        private final Optional<IdempotencyCache.Entry> first;

        private Held(String principal, String key, String owner, Optional<IdempotencyCache.Entry> first) {
            this.principal = principal;
            this.key = key;
            this.owner = owner;
            this.first = first;
        }

        @Override
        public Optional<IdempotencyCache.Entry> first() {
            return first;
        }

        @Override
        public void record(String fingerprint, Resource resource) {
            jdbc.sql("UPDATE idempotency_record SET fingerprint = :fingerprint, resource = :resource,"
                            + " recorded_at = :now WHERE principal = :principal AND key = :key AND owner = :owner")
                    .param("fingerprint", fingerprint)
                    .param("resource", ResourceCodec.toNode(resource).toString())
                    .param("now", now())
                    .param("principal", principal)
                    .param("key", key)
                    .param("owner", owner)
                    .update();
        }

        @Override
        public void close() {
            jdbc.sql("DELETE FROM idempotency_record"
                            + " WHERE principal = :principal AND key = :key AND owner = :owner AND resource IS NULL")
                    .param("principal", principal)
                    .param("key", key)
                    .param("owner", owner)
                    .update();
        }
    }
}
