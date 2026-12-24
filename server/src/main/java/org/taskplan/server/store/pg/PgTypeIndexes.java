package org.taskplan.server.store.pg;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import javax.sql.DataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.taskplan.server.core.Selectors;
import org.taskplan.server.core.TypeDefinition;

/**
 * The partial expression indexes of each type's {@code indexedFields}: per field a GIN index for equality (and array
 * membership) and a btree index for ranges and sort.
 *
 * <p>Declarations arrive from a watch listener, which must return quickly, so the DDL runs on a thread of its own, one
 * declaration after the other. {@code CREATE INDEX CONCURRENTLY} does not block writers. Instances sharing the database
 * take turns through an advisory lock. A failure is logged and leaves lists unindexed but correct; the next declaration of
 * the type, at the latest on the next start, tries again.
 */
final class PgTypeIndexes implements AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger(PgTypeIndexes.class);
    private static final long LOCK_KEY = 0x7461736b706c616eL; // "taskplan"

    private final DataSource dataSource;
    private ExecutorService executor; // guarded by this
    private boolean closed; // guarded by this

    PgTypeIndexes(DataSource dataSource) {
        this.dataSource = dataSource;
    }

    /** Creates the indexes of the type's fields and drops those of fields it no longer lists. */
    void declare(TypeDefinition definition) {
        String type = definition.name(); // [a-z][a-z0-9-]*, checked when the definition was parsed
        String prefix = prefix(type);
        Map<String, String> wanted = new LinkedHashMap<>();
        for (String declared : definition.indexedFields()) {
            String path = declared.endsWith("[]") ? declared.substring(0, declared.length() - 2) : declared;
            if (Selectors.systemFields().contains(path) || !PgExpressions.isPath(path)) {
                continue;
            }
            String value = PgExpressions.value(path);
            String where = " WHERE type = '" + type + "'";
            wanted.put(prefix + hash(path) + "_eq", "USING gin (" + value + " jsonb_path_ops)" + where);
            // an index is kept by its name, so a change of these expressions needs a new one (hence "_ord2")
            wanted.put(
                    prefix + hash(path) + "_ord2",
                    "(" + PgExpressions.rank(value) + ", " + PgExpressions.number(value) + ", "
                            + PgExpressions.prefix(PgExpressions.text(value))
                            + ", plan COLLATE \"C\", id COLLATE \"C\")"
                            + where);
        }
        submit(type, prefix, wanted);
    }

    /** Drops every index of the type. */
    void drop(String type) {
        submit(type, prefix(type), Map.of());
    }

    /** Returns once every declaration made so far is applied. */
    void await() {
        ExecutorService running;
        synchronized (this) {
            running = executor;
        }
        if (running == null) {
            return;
        }
        try {
            running.submit(() -> {}).get();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (ExecutionException e) {
            throw new IllegalStateException(e);
        }
    }

    private synchronized void submit(String type, String prefix, Map<String, String> wanted) {
        if (closed) {
            return;
        }
        if (executor == null) {
            executor = Executors.newSingleThreadExecutor(task -> {
                Thread thread = new Thread(task, "taskplan-pg-indexes");
                thread.setDaemon(true);
                return thread;
            });
        }
        executor.execute(() -> {
            try {
                apply(prefix, wanted);
            } catch (SQLException | RuntimeException e) {
                LOG.warn("cannot update the indexes of type {}; its lists may be slow", type, e);
            }
        });
    }

    private void apply(String prefix, Map<String, String> wanted) throws SQLException {
        // CONCURRENTLY cannot run inside a transaction
        try (Connection connection = dataSource.getConnection()) {
            connection.setAutoCommit(true);
            try (Statement statement = connection.createStatement()) {
                lock(statement);
                try {
                    List<String> present = new ArrayList<>();
                    List<String> invalid = new ArrayList<>();
                    // the prefix holds only letters, digits and '_', which LIKE must take literally
                    try (var rows = statement.executeQuery("SELECT c.relname, i.indisvalid FROM pg_index i"
                            + " JOIN pg_class c ON c.oid = i.indexrelid"
                            + " WHERE i.indrelid = CAST('resource' AS regclass) AND c.relname LIKE '"
                            + prefix.replace("_", "\\_") + "%'")) {
                        while (rows.next()) {
                            (rows.getBoolean(2) ? present : invalid).add(rows.getString(1));
                        }
                    }
                    // an interrupted concurrent build leaves an invalid index, which IF NOT EXISTS would keep
                    for (String name : invalid) {
                        statement.execute("DROP INDEX CONCURRENTLY IF EXISTS " + name);
                    }
                    for (String name : present) {
                        if (!wanted.containsKey(name)) {
                            statement.execute("DROP INDEX CONCURRENTLY IF EXISTS " + name);
                        }
                    }
                    for (Map.Entry<String, String> index : wanted.entrySet()) {
                        if (!present.contains(index.getKey())) {
                            statement.execute("CREATE INDEX CONCURRENTLY IF NOT EXISTS " + index.getKey()
                                    + " ON resource " + index.getValue());
                        }
                    }
                } finally {
                    statement.execute("SELECT pg_advisory_unlock(" + LOCK_KEY + ")");
                }
            }
        }
    }

    /**
     * Polls for the lock: a session blocked in {@code pg_advisory_lock} holds a snapshot, which a concurrent index build of
     * the holder would wait for.
     */
    private void lock(Statement statement) throws SQLException {
        while (true) {
            try (var result = statement.executeQuery("SELECT pg_try_advisory_lock(" + LOCK_KEY + ")")) {
                result.next();
                if (result.getBoolean(1)) {
                    return;
                }
            }
            synchronized (this) {
                if (closed) {
                    throw new SQLException("the store is closing");
                }
            }
            try {
                Thread.sleep(Duration.ofMillis(100));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new SQLException("interrupted while waiting for the index lock", e);
            }
        }
    }

    static String prefix(String type) {
        return "tpx_" + hash(type) + "_";
    }

    /** Index names are limited to 63 characters and to identifier characters; types and paths are not. */
    private static String hash(String text) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest, 0, 8);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is not available", e);
        }
    }

    /** Lets the declaration being applied finish. Calling it twice is harmless. */
    @Override
    public void close() {
        ExecutorService running;
        synchronized (this) {
            closed = true;
            running = executor;
        }
        if (running != null) {
            running.close();
        }
    }
}
