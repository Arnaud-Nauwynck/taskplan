package org.taskplan.server.store.pg;

import java.util.regex.Pattern;

/**
 * The SQL expressions over a body field. Queries and expression indexes are built from the same text, which is what lets
 * PostgreSQL match one against the other.
 *
 * <p>Sort order is that of {@code Selectors.compareValues}: absent or null first, then booleans, numbers, strings, and
 * arrays and objects. It is split into {@link #rank}, {@link #number} and {@link #text}, none of which is ever NULL.
 */
final class PgExpressions {

    /**
     * Strings are indexed by this many leading characters only: a btree entry has a size limit, and a write must not fail
     * because a value is long.
     */
    static final int PREFIX = 200;

    private static final Pattern PATH = Pattern.compile("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)*");

    private PgExpressions() {}

    /** True when {@code path} can be written into SQL: it is made of plain identifiers. */
    static boolean isPath(String path) {
        return PATH.matcher(path).matches();
    }

    /** The jsonb value at {@code path}, which must satisfy {@link #isPath}. */
    static String value(String path) {
        StringBuilder sql = new StringBuilder("(body");
        for (String segment : path.split("\\.")) {
            sql.append(" -> '").append(segment).append('\'');
        }
        return sql.append(')').toString();
    }

    static String rank(String value) {
        return "(CASE coalesce(jsonb_typeof(" + value + "), 'null') WHEN 'null' THEN 0 WHEN 'boolean' THEN 1"
                + " WHEN 'number' THEN 2 WHEN 'string' THEN 3 ELSE 4 END)";
    }

    static String number(String value) {
        return "(CASE jsonb_typeof(" + value + ") WHEN 'number' THEN CAST(" + value + " #>> '{}' AS numeric)"
                + " WHEN 'boolean' THEN CASE WHEN " + value + " #>> '{}' = 'true' THEN 1 ELSE 0 END ELSE 0 END)";
    }

    static String text(String value) {
        return "((CASE jsonb_typeof(" + value + ") WHEN 'string' THEN " + value + " #>> '{}'"
                + " WHEN 'array' THEN CAST(" + value + " AS text) WHEN 'object' THEN CAST(" + value
                + " AS text) ELSE '' END) COLLATE \"C\")";
    }

    static String prefix(String text) {
        return "left(" + text + ", " + PREFIX + ")";
    }
}
