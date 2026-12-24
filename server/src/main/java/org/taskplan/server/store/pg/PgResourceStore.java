package org.taskplan.server.store.pg;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.YearMonth;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.LongConsumer;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import org.taskplan.server.core.ApiExceptions.AlreadyExistsException;
import org.taskplan.server.core.AuditPage;
import org.taskplan.server.core.AuditQuery;
import org.taskplan.server.core.AuditRecord;
import org.taskplan.server.core.Event;
import org.taskplan.server.core.ListQuery;
import org.taskplan.server.core.ListResult;
import org.taskplan.server.core.Mutation;
import org.taskplan.server.core.Resource;
import org.taskplan.server.core.ResourceCodec;
import org.taskplan.server.core.ResourceKey;
import org.taskplan.server.core.ResourceStore;
import org.taskplan.server.core.TextSearch;
import org.taskplan.server.core.TypeDefinition;
import org.taskplan.server.store.StoreSupport;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * PostgreSQL storage backend: current state, CRUD with optimistic concurrency, the single-row revision counter, day-based
 * id counters, the event outbox behind {@link #watch} and the audit log.
 *
 * <p>Writes run in one transaction that first locks the {@code revision} row, so writers are serialized and every mutation
 * of a batch gets the next revision in commit order. The validation rules are those of {@link StoreSupport#plan}, the same
 * as the other backends. The resource rows, their events and their audit records commit together, with a {@code NOTIFY}
 * that wakes the watchers of every server instance on the database (see {@link PgEventTailer}).
 *
 * <p>Events are dropped only by {@link #compact}, run by hand or by {@link #startCompaction}; audit records are never
 * dropped. {@link #close()} stops the background threads and leaves the data source open.
 *
 * <p>Lists run in SQL (see {@link PgListSql}) over the indexes of the migrations and of {@link PgTypeIndexes}. Plans are
 * stored as text, with an {@code ltree} expression index for sub-plan queries. A resource is identified by (type, plan, id); the tree-wide uniqueness of ids is checked above the store.
 */
public final class PgResourceStore implements ResourceStore, AutoCloseable {

    /** Classpath location of the PostgreSQL migrations. */
    public static final String MIGRATIONS = "classpath:db/migration/postgresql";

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final Logger LOG = LoggerFactory.getLogger(PgResourceStore.class);
    private static final DateTimeFormatter PARTITION_NAME = DateTimeFormatter.ofPattern("'audit_y'uuuu'm'MM");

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
    private final PgEventTailer tailer;
    private final PgTypeIndexes typeIndexes;
    /** Months whose audit partition is known to be committed. */
    private final Set<YearMonth> partitions = ConcurrentHashMap.newKeySet();

    private ScheduledExecutorService compaction; // guarded by this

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
        this.tailer = new PgEventTailer(dataSource, jdbc, reads);
        this.typeIndexes = new PgTypeIndexes(dataSource);
    }

    /** Applies the pending migrations to the database behind {@code dataSource}. Idempotent: applied ones are skipped. */
    public static void migrate(DataSource dataSource) {
        Flyway.configure()
                .dataSource(dataSource)
                .locations(MIGRATIONS)
                .javaMigrations(new V4__RecomputeWords(), new V6__RecomputeWords())
                .load()
                .migrate();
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
            PgListSql sql = PgListSql.of(COLUMNS, query, now);
            List<Resource> rows = statement(sql, sql.statement())
                    .query(PgResourceStore::toResource)
                    .list();
            if (sql.exact()) {
                // the statement returned the page, and one row more when another page follows
                String next = null;
                if (query.limit() > 0 && rows.size() > query.limit()) {
                    rows = rows.subList(0, query.limit());
                    next = StoreSupport.continueTokenAfter(query, rows.getLast());
                }
                return new ListResult(rows, revision, next);
            }
            Map<ResourceKey, Resource> objects = new HashMap<>();
            for (Resource row : rows) {
                objects.put(ResourceKey.of(row), row);
            }
            return StoreSupport.page(objects, query, now, revision, objects.keySet());
        });
    }

    /** Creates, in the background, the expression indexes of the type's {@code indexedFields}. */
    @Override
    public void declareIndexes(TypeDefinition definition) {
        typeIndexes.declare(definition);
    }

    @Override
    public void dropIndexes(String type) {
        typeIndexes.drop(type);
    }

    /** Returns once the indexes of every type declared so far are in place. */
    public void awaitIndexes() {
        typeIndexes.await();
    }

    /** The plan PostgreSQL chooses for {@code query}, with sequential scans discouraged; for tests of the indexes. */
    String explain(ListQuery query) {
        return explain(query, false);
    }

    /** The plan of {@code query}; with {@code seqScans}, the one PostgreSQL chooses when nothing is discouraged. */
    String explain(ListQuery query, boolean seqScans) {
        return reads.execute(status -> {
            if (!seqScans) {
                jdbc.sql("SET LOCAL enable_seqscan = off").update();
            }
            PgListSql sql = PgListSql.of(COLUMNS, query, clock.instant());
            return String.join(
                    "\n",
                    statement(sql, "EXPLAIN " + sql.statement())
                            .query(String.class)
                            .list());
        });
    }

    private JdbcClient.StatementSpec statement(PgListSql sql, String text) {
        JdbcClient.StatementSpec spec = jdbc.sql(text);
        for (Map.Entry<String, Object> param : sql.params().entrySet()) {
            spec = sql.nullableParams().contains(param.getKey())
                    ? spec.param(param.getKey(), param.getValue(), Types.VARCHAR)
                    : spec.param(param.getKey(), param.getValue());
        }
        return spec;
    }

    @Override
    public List<Resource> commit(List<Mutation> mutations) {
        return commit(mutations, () -> {});
    }

    @Override
    public List<Resource> commit(List<Mutation> mutations, Runnable guard) {
        Set<YearMonth> created = new HashSet<>();
        List<Resource> results = writes.execute(status -> {
            // Serializes all writers: the revision is read under the lock and written back before commit.
            long revision = jdbc.sql("SELECT value FROM revision WHERE id = 1 FOR UPDATE")
                    .query(Long.class)
                    .single();
            // under the row lock: the guard's reads join this transaction and see every committed write
            guard.run();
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
                                                + " expire_time = :expireTime, deletion_time = :deletionTime,"
                                                + " words = string_to_array(:words, ' ')"
                                                + " WHERE type = :type AND plan = :plan AND id = :id"),
                                        change.getValue())
                                .update();
                    } else {
                        bind(
                                        jdbc.sql("INSERT INTO resource (" + COLUMNS + ", words) VALUES ("
                                                + UPSERT_VALUES + ", string_to_array(:words, ' '))"),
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
            if (!plan.events().isEmpty()) {
                plan.events().forEach(event -> insertEvent(event, now));
                plan.audit().forEach(record -> insertAudit(record, created));
                // delivered by PostgreSQL only after this transaction commits
                jdbc.sql("SELECT pg_notify(:channel, :revision)")
                        .param("channel", PgEventTailer.CHANNEL)
                        .param("revision", Long.toString(plan.revision()))
                        .query((rs, row) -> 0)
                        .single();
            }
            return plan.results();
        });
        partitions.addAll(created);
        try {
            // watchers of this instance see the write before it is acknowledged
            tailer.dispatch();
        } catch (RuntimeException e) {
            // the write is committed: the listener thread delivers it later
            LOG.warn("cannot deliver the events of a committed write yet", e);
        }
        return results;
    }

    @Override
    public long currentRevision() {
        return jdbc.sql("SELECT value FROM revision WHERE id = 1")
                .query(Long.class)
                .single();
    }

    @Override
    public AuditPage audit(AuditQuery query) {
        StringBuilder sql = new StringBuilder(
                "SELECT revision, time, actor, verb, type, plan, id, patch, request_id, impersonated_by FROM audit"
                        + " WHERE revision > :after");
        Map<String, Object> params = new HashMap<>();
        params.put("after", StoreSupport.auditAfter(query));
        // one more than the page, so that the page knows whether another one follows
        params.put("limit", query.limit() + 1L);
        filter(sql, params, "type = :type", "type", query.type());
        filter(sql, params, "plan = :plan", "plan", query.plan());
        filter(sql, params, "id = :id", "id", query.id());
        filter(sql, params, "actor = :actor", "actor", query.actor());
        filter(sql, params, "time >= :since", "since", utcOrNull(query.since()));
        sql.append(" ORDER BY revision LIMIT :limit");
        List<AuditRecord> records = jdbc.sql(sql.toString())
                .params(params)
                .query(PgResourceStore::toAuditRecord)
                .list();
        return StoreSupport.audit(records, query);
    }

    @Override
    public Subscription watch(long fromRevision, Consumer<Event> listener) {
        return watch(fromRevision, listener, compacted -> {});
    }

    @Override
    public Subscription watch(long fromRevision, Consumer<Event> listener, LongConsumer onGone) {
        return tailer.watch(fromRevision, listener, onGone);
    }

    @Override
    public void compact(long upToRevision) {
        // the watchers of this instance get the events before they are deleted
        tailer.dispatch();
        writes.executeWithoutResult(status -> {
            long revision = jdbc.sql("SELECT value FROM revision WHERE id = 1 FOR UPDATE")
                    .query(Long.class)
                    .single();
            if (upToRevision > revision) {
                throw new IllegalArgumentException("cannot compact beyond current revision " + revision);
            }
            jdbc.sql("DELETE FROM event WHERE revision <= :upTo")
                    .param("upTo", upToRevision)
                    .update();
            jdbc.sql("UPDATE revision SET compacted = GREATEST(compacted, :upTo) WHERE id = 1")
                    .param("upTo", upToRevision)
                    .update();
        });
    }

    /** Compacts the events written more than {@code retention} ago. */
    public void compactOlderThan(Duration retention) {
        jdbc
                .sql("SELECT max(revision) FROM event WHERE time < :cutoff")
                .param("cutoff", utc(clock.instant().minus(retention)))
                .query((rs, row) -> rs.getObject(1, Long.class))
                .list()
                .stream()
                .filter(Objects::nonNull)
                .forEach(this::compact);
    }

    /** Compacts the events at least {@code retainRevisions} revisions behind the current one; 0 compacts none. */
    public void compactBeyond(long retainRevisions) {
        if (retainRevisions <= 0) {
            return;
        }
        jdbc
                .sql("SELECT max(revision) FROM event"
                        + " WHERE revision <= (SELECT value FROM revision WHERE id = 1) - :retain")
                .param("retain", retainRevisions)
                .query((rs, row) -> rs.getObject(1, Long.class))
                .list()
                .stream()
                .filter(Objects::nonNull)
                .forEach(this::compact);
    }

    /**
     * Runs {@link #compactOlderThan} and {@link #compactBeyond} every {@code interval} until {@link #close()}, so that
     * whichever limit is reached first applies. Every instance may run it: compactions are serialized by the revision row
     * lock.
     */
    public synchronized void startCompaction(Duration retention, long retainRevisions, Duration interval) {
        if (compaction != null) {
            throw new IllegalStateException("compaction is already started");
        }
        compaction = Executors.newSingleThreadScheduledExecutor(task -> {
            Thread thread = new Thread(task, "taskplan-pg-compaction");
            thread.setDaemon(true);
            return thread;
        });
        compaction.scheduleWithFixedDelay(
                () -> {
                    try {
                        compactOlderThan(retention);
                        compactBeyond(retainRevisions);
                    } catch (RuntimeException e) {
                        LOG.warn("event compaction failed; retrying at the next interval", e);
                    }
                },
                interval.toMillis(),
                interval.toMillis(),
                TimeUnit.MILLISECONDS);
    }

    @Override
    public synchronized void close() {
        if (compaction != null) {
            compaction.close();
        }
        tailer.close();
        typeIndexes.close();
    }

    /**
     * The state lives in the database, which is durable at every acknowledged write, so there is nothing to write: the
     * answer is the current revision. A backup of the database taken after the response restores at least that revision.
     */
    @Override
    public long snapshot() {
        return currentRevision();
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

    private void insertEvent(Event event, Instant now) {
        String previous = null;
        if (event.previousLabels() != null) {
            ObjectNode labels = JSON.createObjectNode();
            event.previousLabels().forEach(labels::put);
            previous = labels.toString();
        }
        jdbc.sql("INSERT INTO event (revision, type, plan, id, event_type, object, previous_labels,"
                        + " previous_fields, time)"
                        + " VALUES (:revision, :type, :plan, :id, :eventType, CAST(:object AS jsonb),"
                        + " CAST(:previousLabels AS jsonb), CAST(:previousFields AS jsonb), :time)")
                .param("revision", event.version())
                .param("type", event.key().type())
                .param("plan", event.key().plan())
                .param("id", event.key().id())
                .param("eventType", event.type().name())
                .param("object", ResourceCodec.toJson(event.object()))
                .param("previousLabels", previous, Types.VARCHAR)
                .param(
                        "previousFields",
                        event.previousFields() == null
                                ? null
                                : event.previousFields().toString(),
                        Types.VARCHAR)
                .param("time", utc(now))
                .update();
    }

    /**
     * Inserts one audit record, creating the partition of its month first when needed. Called under the revision row lock,
     * so two writers never create the same partition at once.
     *
     * @param created collects the months checked in this transaction; they are only remembered once it commits
     */
    private void insertAudit(AuditRecord record, Set<YearMonth> created) {
        YearMonth month = YearMonth.from(utc(record.time()));
        if (!partitions.contains(month) && created.add(month)) {
            // identifiers and bounds cannot be bound parameters; all are formatted from the month
            jdbc.sql("CREATE TABLE IF NOT EXISTS " + PARTITION_NAME.format(month) + " PARTITION OF audit FOR VALUES"
                            + " FROM ('" + month.atDay(1) + " 00:00:00+00') TO ('"
                            + month.plusMonths(1).atDay(1) + " 00:00:00+00')")
                    .update();
        }
        jdbc.sql("INSERT INTO audit (revision, time, actor, verb, type, plan, id, patch, request_id, impersonated_by)"
                        + " VALUES (:revision, :time, :actor, :verb, :type, :plan, :id, CAST(:patch AS jsonb),"
                        + " :requestId, :impersonatedBy)")
                .param("revision", record.revision())
                .param("time", utc(record.time()))
                .param("actor", record.actor())
                .param("verb", record.verb())
                .param("type", record.type())
                .param("plan", record.plan())
                .param("id", record.id())
                .param("patch", record.patch().toString())
                .param("requestId", record.requestId(), Types.VARCHAR)
                .param("impersonatedBy", record.impersonatedBy(), Types.VARCHAR)
                .update();
    }

    private static void filter(
            StringBuilder sql, Map<String, Object> params, String condition, String name, Object value) {
        if (value != null) {
            sql.append(" AND ").append(condition);
            params.put(name, value);
        }
    }

    private static AuditRecord toAuditRecord(ResultSet rs, int rowNum) throws SQLException {
        return new AuditRecord(
                rs.getLong("revision"),
                instant(rs, "time"),
                rs.getString("actor"),
                rs.getString("verb"),
                rs.getString("type"),
                rs.getString("plan"),
                rs.getString("id"),
                json(rs, "patch"),
                rs.getString("request_id"),
                rs.getString("impersonated_by"));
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
                .param("deletionTime", utcOrNull(resource.deletionTime()), Types.TIMESTAMP_WITH_TIMEZONE)
                .param("words", words(resource.body()));
    }

    /** The distinct tokens of every string of the body, separated by spaces, which no token holds. */
    static String words(JsonNode body) {
        Set<String> words = new LinkedHashSet<>();
        collectWords(body, words);
        return String.join(" ", words);
    }

    private static void collectWords(JsonNode node, Set<String> words) {
        if (node.isString()) {
            for (String word : TextSearch.tokenize(node.stringValue())) {
                if (word.length() <= PgListSql.MAX_WORD) {
                    words.add(word);
                }
            }
        } else {
            node.forEach(child -> collectWords(child, words));
        }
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
