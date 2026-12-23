package org.taskplan.server.store.pg;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Consumer;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import org.taskplan.server.core.ApiExceptions.AlreadyExistsException;
import org.taskplan.server.core.AuditPage;
import org.taskplan.server.core.AuditQuery;
import org.taskplan.server.core.Event;
import org.taskplan.server.core.ListQuery;
import org.taskplan.server.core.ListResult;
import org.taskplan.server.core.Mutation;
import org.taskplan.server.core.Resource;
import org.taskplan.server.core.ResourceCodec;
import org.taskplan.server.core.ResourceKey;
import org.taskplan.server.core.ResourceStore;
import org.taskplan.server.store.StoreSupport;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * PostgreSQL storage backend, first milestone (bead taskplan-rxz.13): current state, CRUD with optimistic concurrency, the
 * single-row revision counter and day-based id counters.
 *
 * <p>Writes run in one transaction that first locks the {@code revision} row, so writers are serialized and every mutation
 * of a batch gets the next revision in commit order. The validation rules are those of {@link StoreSupport#plan}, the same
 * as the other backends; the events and audit records it computes are not persisted yet, and {@link #watch}, {@link #audit},
 * {@link #compact} and {@link #snapshot} are not implemented here (they belong to the event outbox, bead taskplan-rxz.14).
 *
 * <p>Plans are stored as text, not {@code ltree}: a plan segment may contain {@code -}, which {@code ltree} labels do not
 * allow. A resource is identified by (type, plan, id); the tree-wide uniqueness of ids is checked above the store.
 */
public final class PgResourceStore implements ResourceStore {

    /** Classpath location of the PostgreSQL migrations. */
    public static final String MIGRATIONS = "classpath:db/migration/postgresql";

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private static final String COLUMNS = "type, id, plan, version, created_time, updated_time, created_by, updated_by,"
            + " labels, body, owner_references, finalizers, expire_time, deletion_time";

    /** Upsert-style write of every column, used for both INSERT and UPDATE of a resource. */
    private static final String UPSERT_VALUES = ":type, :id, :plan, :version, :createdTime, :updatedTime, :createdBy,"
            + " :updatedBy, CAST(:labels AS jsonb), CAST(:body AS jsonb), CAST(:ownerReferences AS jsonb),"
            + " CAST(:finalizers AS jsonb), :expireTime, :deletionTime";

    private final JdbcClient jdbc;
    private final TransactionTemplate writes;
    private final TransactionTemplate reads;
    private final Clock clock;

    /**
     * A store over {@code dataSource}, which must already be migrated ({@link #migrate(DataSource)}).
     *
     * @param clock the server clock: expiry decisions use its time
     */
    public PgResourceStore(DataSource dataSource, Clock clock) {
        this.jdbc = JdbcClient.create(dataSource);
        DataSourceTransactionManager transactions = new DataSourceTransactionManager(dataSource);
        this.writes = new TransactionTemplate(transactions);
        this.reads = new TransactionTemplate(transactions);
        this.reads.setReadOnly(true);
        // A list must see the rows as of the revision it reports.
        this.reads.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
        this.clock = clock;
    }

    /** Applies the pending migrations to the database behind {@code dataSource}. Idempotent: applied ones are skipped. */
    public static void migrate(DataSource dataSource) {
        Flyway.configure().dataSource(dataSource).locations(MIGRATIONS).load().migrate();
    }

    @Override
    public Optional<Resource> get(ResourceKey key) {
        Instant now = clock.instant();
        return findByKey(key).filter(resource -> !resource.isExpired(now));
    }

    @Override
    public List<Resource> withId(String type, String id) {
        Instant now = clock.instant();
        return jdbc
                .sql("SELECT " + COLUMNS + " FROM resource WHERE type = :type AND id = :id")
                .param("type", type)
                .param("id", id)
                .query(PgResourceStore::toResource)
                .list()
                .stream()
                .filter(resource -> !resource.isExpired(now))
                .toList();
    }

    @Override
    public List<Resource> expired() {
        OffsetDateTime now = utc(clock.instant());
        return jdbc.sql("SELECT " + COLUMNS + " FROM resource WHERE expire_time IS NOT NULL AND expire_time <= :now")
                .param("now", now)
                .query(PgResourceStore::toResource)
                .list();
    }

    @Override
    public Optional<Resource> expiredUnder(ResourceKey key) {
        Instant now = clock.instant();
        return findByKey(key).filter(resource -> resource.isExpired(now));
    }

    @Override
    public ListResult list(ListQuery query) {
        Instant now = clock.instant();
        return reads.execute(status -> {
            long revision = currentRevision();
            List<Resource> rows = jdbc.sql("SELECT " + COLUMNS + " FROM resource WHERE type = :type")
                    .param("type", query.type())
                    .query(PgResourceStore::toResource)
                    .list();
            Map<ResourceKey, Resource> objects = new HashMap<>();
            for (Resource row : rows) {
                objects.put(ResourceKey.of(row), row);
            }
            return StoreSupport.page(objects, query, now, revision, objects.keySet());
        });
    }

    @Override
    public List<Resource> commit(List<Mutation> mutations) {
        return writes.execute(status -> {
            // Serializes all writers: the revision is read under the lock and written back before commit.
            long revision = jdbc.sql("SELECT value FROM revision WHERE id = 1 FOR UPDATE")
                    .query(Long.class)
                    .single();
            Instant now = clock.instant();
            Map<ResourceKey, Resource> objects = loadTouched(mutations);
            StoreSupport.Plan plan = StoreSupport.plan(objects, mutations, revision, now);

            // Removals first: a key deleted and re-created in one batch ends up as an update of its row.
            plan.changes().forEach((key, after) -> {
                if (after == null) {
                    jdbc.sql("DELETE FROM resource WHERE type = :type AND plan = :plan AND id = :id")
                            .param("type", key.type())
                            .param("plan", key.plan())
                            .param("id", key.id())
                            .update();
                }
            });
            for (Map.Entry<ResourceKey, Resource> change : plan.changes().entrySet()) {
                if (change.getValue() == null) {
                    continue;
                }
                try {
                    if (objects.containsKey(change.getKey())) {
                        bind(
                                        jdbc.sql("UPDATE resource SET version = :version,"
                                                + " created_time = :createdTime, updated_time = :updatedTime,"
                                                + " created_by = :createdBy, updated_by = :updatedBy,"
                                                + " labels = CAST(:labels AS jsonb), body = CAST(:body AS jsonb),"
                                                + " owner_references = CAST(:ownerReferences AS jsonb),"
                                                + " finalizers = CAST(:finalizers AS jsonb),"
                                                + " expire_time = :expireTime, deletion_time = :deletionTime"
                                                + " WHERE type = :type AND plan = :plan AND id = :id"),
                                        change.getValue())
                                .update();
                    } else {
                        bind(
                                        jdbc.sql("INSERT INTO resource (" + COLUMNS + ") VALUES (" + UPSERT_VALUES
                                                + ")"),
                                        change.getValue())
                                .update();
                    }
                } catch (DuplicateKeyException e) {
                    // The primary key is the last guard against a duplicate create.
                    throw new AlreadyExistsException(
                            "resource already exists: " + change.getKey(),
                            change.getKey().toString());
                }
            }
            jdbc.sql("UPDATE revision SET value = :value WHERE id = 1")
                    .param("value", plan.revision())
                    .update();
            return plan.results();
        });
    }

    @Override
    public long currentRevision() {
        return jdbc.sql("SELECT value FROM revision WHERE id = 1")
                .query(Long.class)
                .single();
    }

    @Override
    public AuditPage audit(AuditQuery query) {
        throw new UnsupportedOperationException("PostgreSQL audit table is not implemented yet (taskplan-rxz.14)");
    }

    @Override
    public Subscription watch(long fromRevision, Consumer<Event> listener) {
        throw new UnsupportedOperationException("PostgreSQL event outbox is not implemented yet (taskplan-rxz.14)");
    }

    @Override
    public void compact(long upToRevision) {
        throw new UnsupportedOperationException("PostgreSQL event compaction is not implemented yet (taskplan-rxz.14)");
    }

    @Override
    public long snapshot() {
        throw new UnsupportedOperationException("the PostgreSQL backend keeps no snapshots; use database backups");
    }

    @Override
    public String nextDayId(LocalDate day) {
        String dayText = day.toString();
        long next = jdbc.sql("INSERT INTO id_counter (day, next) VALUES (:day, 1)"
                        + " ON CONFLICT (day) DO UPDATE SET next = id_counter.next + 1 RETURNING next")
                .param("day", dayText)
                .query(Long.class)
                .single();
        return dayText + ":" + next;
    }

    /**
     * The stored rows, expired ones included, under the keys named by the batch: the state {@link StoreSupport#plan} validates
     * against.
     */
    private Map<ResourceKey, Resource> loadTouched(List<Mutation> mutations) {
        Map<ResourceKey, Resource> objects = new HashMap<>();
        for (Mutation mutation : mutations) {
            ResourceKey key = switch (mutation) {
                case Mutation.Create create -> ResourceKey.of(create.resource());
                case Mutation.Update update -> ResourceKey.of(update.resource());
                case Mutation.Delete delete -> delete.key();
                case Mutation.Expire expire -> expire.key();
            };
            findByKey(key).ifPresent(row -> objects.put(key, row));
        }
        return objects;
    }

    /** The row stored under {@code key}: same type and id, and the same plan; absent rows in other plans are not returned. */
    private Optional<Resource> findByKey(ResourceKey key) {
        return jdbc.sql("SELECT " + COLUMNS + " FROM resource WHERE type = :type AND id = :id AND plan = :plan")
                .param("type", key.type())
                .param("id", key.id())
                .param("plan", key.plan())
                .query(PgResourceStore::toResource)
                .optional();
    }

    private static JdbcClient.StatementSpec bind(JdbcClient.StatementSpec spec, Resource resource) {
        return spec.param("type", resource.type())
                .param("id", resource.id())
                .param("plan", resource.plan())
                .param("version", resource.version())
                .param("createdTime", utc(resource.createdTime()))
                .param("updatedTime", utc(resource.updatedTime()))
                .param("createdBy", resource.createdBy())
                .param("updatedBy", resource.updatedBy())
                .param("labels", labelsJson(resource).toString())
                .param("body", resource.body().toString())
                .param("ownerReferences", ownersJson(resource).toString())
                .param("finalizers", finalizersJson(resource).toString())
                .param("expireTime", utcOrNull(resource.expireTime()), Types.TIMESTAMP_WITH_TIMEZONE)
                .param("deletionTime", utcOrNull(resource.deletionTime()), Types.TIMESTAMP_WITH_TIMEZONE);
    }

    private static ObjectNode labelsJson(Resource resource) {
        ObjectNode labels = JSON.createObjectNode();
        resource.labels().forEach(labels::put);
        return labels;
    }

    private static ArrayNode ownersJson(Resource resource) {
        ArrayNode owners = JSON.createArrayNode();
        resource.ownerReferences()
                .forEach(owner -> owners.addObject().put("type", owner.type()).put("id", owner.id()));
        return owners;
    }

    private static ArrayNode finalizersJson(Resource resource) {
        ArrayNode names = JSON.createArrayNode();
        resource.finalizers().forEach(names::add);
        return names;
    }

    private static Resource toResource(ResultSet rs, int rowNum) throws SQLException {
        return new Resource(
                rs.getString("type"),
                rs.getString("plan"),
                rs.getString("id"),
                rs.getLong("version"),
                instant(rs, "created_time"),
                instant(rs, "updated_time"),
                rs.getString("created_by"),
                rs.getString("updated_by"),
                ResourceCodec.parseLabels(json(rs, "labels")),
                instantOrNull(rs, "expire_time"),
                (ObjectNode) json(rs, "body"),
                ResourceCodec.parseOwnerReferences(json(rs, "owner_references")),
                ResourceCodec.parseFinalizers(json(rs, "finalizers")),
                instantOrNull(rs, "deletion_time"));
    }

    private static JsonNode json(ResultSet rs, String column) throws SQLException {
        return JSON.readTree(rs.getString(column));
    }

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        return rs.getObject(column, OffsetDateTime.class).toInstant();
    }

    private static Instant instantOrNull(ResultSet rs, String column) throws SQLException {
        OffsetDateTime value = rs.getObject(column, OffsetDateTime.class);
        return value == null ? null : value.toInstant();
    }

    private static OffsetDateTime utc(Instant instant) {
        return instant.atOffset(ZoneOffset.UTC);
    }

    private static OffsetDateTime utcOrNull(Instant instant) {
        return instant == null ? null : utc(instant);
    }
}
