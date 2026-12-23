package org.taskplan.server.store.pg;

import java.sql.SQLException;
import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;

/**
 * Recomputes {@code resource.words} again: the tokenizer that {@link V4__RecomputeWords} and later writes used split
 * words at supplementary-plane letters and dropped those letters.
 */
final class V6__RecomputeWords extends BaseJavaMigration {

    @Override
    public void migrate(Context context) throws SQLException {
        new V4__RecomputeWords().migrate(context);
    }
}
