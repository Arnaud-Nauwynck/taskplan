package org.taskplan.server.store.pg;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;
import tools.jackson.databind.json.JsonMapper;

/**
 * Recomputes {@code resource.words} with the store's own tokenizer. The SQL backfill of V3 lowercases and classifies
 * characters as the database's locale does, which is not what {@code TextSearch.tokenize} does; a token missing from
 * {@code words} hides the resource from {@code q=}.
 */
final class V4__RecomputeWords extends BaseJavaMigration {

    private static final int BATCH = 500;
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private record Row(String type, String plan, String id, String body) {}

    @Override
    public void migrate(Context context) throws SQLException {
        Connection connection = context.getConnection();
        // the writers' lock: no server still running may change a body between its read and the update of its words
        try (Statement statement = connection.createStatement()) {
            statement.execute("SELECT value FROM revision WHERE id = 1 FOR UPDATE");
        }
        try (PreparedStatement select = connection.prepareStatement("SELECT type, plan, id, body::text FROM resource"
                        + " WHERE (type, plan, id) > (?, ?, ?) ORDER BY type, plan, id LIMIT " + BATCH);
                PreparedStatement update = connection.prepareStatement(
                        "UPDATE resource SET words = string_to_array(?, ' ') WHERE type = ? AND plan = ? AND id = ?")) {
            Row last = new Row("", "", "", null);
            List<Row> rows;
            do {
                rows = read(select, last);
                for (Row row : rows) {
                    update.setString(1, PgResourceStore.words(JSON.readTree(row.body())));
                    update.setString(2, row.type());
                    update.setString(3, row.plan());
                    update.setString(4, row.id());
                    update.addBatch();
                    last = row;
                }
                update.executeBatch();
            } while (rows.size() == BATCH);
        }
    }

    private static List<Row> read(PreparedStatement select, Row after) throws SQLException {
        select.setString(1, after.type());
        select.setString(2, after.plan());
        select.setString(3, after.id());
        List<Row> rows = new ArrayList<>(BATCH);
        try (ResultSet result = select.executeQuery()) {
            while (result.next()) {
                rows.add(new Row(result.getString(1), result.getString(2), result.getString(3), result.getString(4)));
            }
        }
        return rows;
    }
}
