package org.taskplan.server.store.pg;

import java.util.Optional;
import javax.sql.DataSource;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.taskplan.server.core.SharedSecrets;

/** {@link SharedSecrets} in the {@code server_secret} table. */
public final class PgSharedSecrets implements SharedSecrets {

    private final JdbcClient jdbc;

    /** Secrets in {@code dataSource}, which must already be migrated. */
    public PgSharedSecrets(DataSource dataSource) {
        this.jdbc = JdbcClient.create(dataSource);
    }

    @Override
    public Optional<String> get(String name) {
        return jdbc.sql("SELECT value FROM server_secret WHERE name = :name")
                .param("name", name)
                .query(String.class)
                .optional();
    }

    @Override
    public String putIfAbsent(String name, String value) {
        int inserted = jdbc.sql(
                        "INSERT INTO server_secret (name, value) VALUES (:name, :value) ON CONFLICT (name) DO NOTHING")
                .param("name", name)
                .param("value", value)
                .update();
        return inserted == 1 ? value : get(name).orElseThrow();
    }

    @Override
    public void put(String name, String value) {
        jdbc.sql("INSERT INTO server_secret (name, value) VALUES (:name, :value)"
                        + " ON CONFLICT (name) DO UPDATE SET value = excluded.value")
                .param("name", name)
                .param("value", value)
                .update();
    }
}
