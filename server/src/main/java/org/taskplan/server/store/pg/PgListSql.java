package org.taskplan.server.store.pg;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import org.taskplan.server.core.ListQuery;
import org.taskplan.server.core.PlanPath;
import org.taskplan.server.core.ResourceNames;
import org.taskplan.server.core.ResourceValidationException;
import org.taskplan.server.core.Selectors;
import org.taskplan.server.core.Selectors.FieldOp;
import org.taskplan.server.core.Selectors.FieldRequirement;
import org.taskplan.server.core.Selectors.Kind;
import org.taskplan.server.core.Selectors.LabelRequirement;
import org.taskplan.server.core.Selectors.SortKey;
import org.taskplan.server.core.TextSearch;
import org.taskplan.server.store.StoreSupport;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * A {@link ListQuery} as SQL over the {@code resource} table.
 *
 * <p>When {@link #exact()}, the statement returns the page itself: filtered, sorted, after the continue token and limited to
 * one row more than the page. Otherwise (a full-text condition, or a requirement SQL cannot state faithfully) it returns a
 * superset of the matches, and {@link StoreSupport#page} filters, sorts and pages them.
 *
 * <p>Two differences from the in-memory evaluation, both on values no selector is meant for: a non-empty object or nested
 * array never equals a value, and arrays and objects sort among themselves by PostgreSQL's JSON text.
 *
 * <p>The type and field paths are written into the statement, not bound: a partial expression index is only used when the
 * planner sees them. Both are checked against strict patterns first. Every value is bound.
 */
final class PgListSql {

    /** Longer tokens are not stored in {@code words}. */
    static final int MAX_WORD = 500;

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final Map<String, String> COLUMNS = Map.of(
            "type", "type",
            "plan", "plan",
            "id", "id",
            "version", "version",
            "createdTime", "created_time",
            "updatedTime", "updated_time",
            "createdBy", "created_by",
            "updatedBy", "updated_by",
            "expireTime", "expire_time");

    private final StringBuilder where = new StringBuilder();
    private final Map<String, Object> params = new HashMap<>();
    private final Set<String> nullable = new LinkedHashSet<>();
    private String order = "";
    private boolean exact;
    private int counter;

    private PgListSql() {}

    /**
     * @param columns the columns to select
     * @param now the time expiry is judged at
     */
    static PgListSql of(String columns, ListQuery query, Instant now) {
        PgListSql sql = new PgListSql();
        sql.exact = query.textSearch().isNone();
        // ListQuery has checked the type against [a-z][a-z0-9-]*
        sql.where
                .append("SELECT ")
                .append(columns)
                .append(" FROM resource WHERE type = '")
                .append(query.type())
                .append('\'');
        sql.and("(expire_time IS NULL OR expire_time > " + sql.bind(now.atOffset(ZoneOffset.UTC)) + ")");
        sql.plans(query);
        query.labelSelector().requirements().forEach(sql::label);
        query.fieldSelector().requirements().forEach(sql::field);
        sql.text(query.textSearch());
        List<SortKey> sort = query.sort().isEmpty() ? ListQuery.DEFAULT_SORT : query.sort();
        if (sort.stream().anyMatch(key -> !COLUMNS.containsKey(key.path()) && !PgExpressions.isPath(key.path()))) {
            sql.exact = false;
        }
        if (sql.exact) {
            sql.page(query, sort);
        }
        return sql;
    }

    String statement() {
        return where + order;
    }

    Map<String, Object> params() {
        return params;
    }

    /** The parameters that may be null, which the driver needs a type for. */
    Set<String> nullableParams() {
        return nullable;
    }

    boolean exact() {
        return exact;
    }

    private void and(String condition) {
        where.append(" AND ").append(condition);
    }

    private String bind(Object value) {
        String name = "p" + counter++;
        params.put(name, value);
        return ":" + name;
    }

    private String bindNullable(String value) {
        String name = "p" + counter++;
        params.put(name, value);
        nullable.add(name);
        return ":" + name;
    }

    private String jsonb(String json) {
        return "CAST(" + bind(json) + " AS jsonb)";
    }

    private void plans(ListQuery query) {
        if (query.plans().isEmpty()
                || query.includeSubPlans() && query.plans().stream().anyMatch(PlanPath::coversEveryPlan)) {
            return;
        }
        List<String> any = new ArrayList<>();
        for (String plan : query.plans()) {
            try {
                ResourceNames.checkPlan(plan);
            } catch (ResourceValidationException e) {
                continue; // no stored plan can match it
            }
            any.add(
                    query.includeSubPlans()
                            ? "text2ltree(plan) <@ text2ltree(" + bind(plan) + ")"
                            : "plan = " + bind(plan));
        }
        and(any.isEmpty() ? "FALSE" : "(" + String.join(" OR ", any) + ")");
    }

    private void label(LabelRequirement requirement) {
        String key = requirement.key();
        switch (requirement.op()) {
            case EXISTS -> and("jsonb_exists(labels, " + bind(key) + ")");
            case NOT_EXISTS -> and("NOT jsonb_exists(labels, " + bind(key) + ")");
            case EQUALS, IN -> and(anyLabel(key, requirement.values()));
            case NOT_EQUALS, NOT_IN -> and("NOT " + anyLabel(key, requirement.values()));
        }
    }

    private String anyLabel(String key, Set<String> values) {
        if (values.isEmpty()) {
            return "(FALSE)";
        }
        return values.stream()
                .map(value -> {
                    ObjectNode entry = JSON.createObjectNode().put(key, value);
                    return "labels @> " + jsonb(entry.toString());
                })
                .collect(Collectors.joining(" OR ", "(", ")"));
    }

    private void field(FieldRequirement requirement) {
        String path = requirement.path();
        if (requirement.values().stream().anyMatch(value -> value.indexOf('\0') >= 0)) {
            exact = false; // PostgreSQL text cannot hold it
        } else if (COLUMNS.containsKey(path)) {
            systemField(requirement);
        } else if (PgExpressions.isPath(path)) {
            bodyField(requirement);
        } else {
            exact = false;
        }
    }

    private void systemField(FieldRequirement requirement) {
        String column = COLUMNS.get(requirement.path());
        FieldOp op = requirement.op();
        Kind kind = Selectors.systemKind(requirement.path()).orElseThrow();
        List<Object> values = new ArrayList<>();
        for (String value : requirement.values()) {
            switch (kind) {
                case TIME -> {
                    Instant time;
                    try {
                        time = Instant.parse(value);
                    } catch (DateTimeParseException e) {
                        throw new IllegalStateException("FieldRequirement checks its times", e);
                    }
                    if (time.getNano() % 1_000 != 0) {
                        exact = false; // finer than timestamptz
                        return;
                    }
                    values.add(time.atOffset(ZoneOffset.UTC));
                }
                case NUMBER -> {
                    BigDecimal number = Selectors.number(value);
                    if (number != null) {
                        values.add(number); // anything else equals no number
                    }
                }
                case TEXT -> values.add(value);
            }
        }
        if (op.isRange()) {
            // only numbers and times are ordered, and their values are checked
            and(column + " " + operator(op) + " " + bind(values.getFirst()));
            return;
        }
        String any = values.isEmpty()
                ? "FALSE"
                : values.stream()
                        .map(value -> column + " = " + bind(value))
                        .collect(Collectors.joining(" OR ", "(", ")"));
        // an absent expireTime differs from every value
        and(op == FieldOp.NE ? "NOT coalesce(" + any + ", FALSE)" : any);
    }

    private void bodyField(FieldRequirement requirement) {
        String field = PgExpressions.value(requirement.path());
        FieldOp op = requirement.op();
        if (requirement.kind() == Kind.TIME || op.isRange() && requirement.rangeKind() == Kind.TIME) {
            exact = false; // a cast of stored text to timestamptz may fail, so dates are compared in Java
        } else if (op.isRange()) {
            BigDecimal number = Selectors.number(requirement.value());
            and(
                    number == null
                            ? "FALSE"
                            : "(" + PgExpressions.rank(field) + " = 1 AND " + PgExpressions.number(field) + " "
                                    + operator(op) + " " + bind(number) + ")");
        } else {
            String any = requirement.values().stream()
                    .map(value -> equalsValue(field, value))
                    .collect(Collectors.joining(" OR ", "(", ")"));
            and(op == FieldOp.NE ? "NOT coalesce(" + any + ", FALSE)" : any);
        }
    }

    /**
     * The field equals the value, or is an array with such an element. The containment conditions are what the GIN index of
     * the field answers; the second half compares numbers by value and everything else by text, as the selector does.
     */
    private String equalsValue(String field, String value) {
        List<String> candidates = new ArrayList<>();
        candidates.add(JSON.writeValueAsString(value));
        if (value.equals("true")
                || value.equals("false")
                || value.equals("null")
                || value.equals("{}")
                || value.equals("[]")) {
            candidates.add(value);
        }
        BigDecimal number = Selectors.number(value);
        if (number != null) {
            candidates.add(number.toString());
        }
        String contains = candidates.stream()
                .map(json -> field + " @> " + jsonb(json))
                .collect(Collectors.joining(" OR ", "(", ")"));
        String bound = bind(value);
        String numeric = number == null ? null : bind(number);
        return "(" + contains + " AND CASE jsonb_typeof(" + field + ") WHEN 'array' THEN EXISTS (SELECT 1 FROM"
                + " jsonb_array_elements(" + field + ") AS element(item) WHERE " + same("item", bound, numeric)
                + ") WHEN 'null' THEN FALSE ELSE " + same(field, bound, numeric) + " END)";
    }

    /** The jsonb scalar {@code json} equals the value: a number only a number, anything else its text. */
    private static String same(String json, String text, String number) {
        String asNumber = number == null ? "FALSE" : "CAST(" + json + " #>> '{}' AS numeric) = " + number;
        return "CASE jsonb_typeof(" + json + ") WHEN 'number' THEN " + asNumber + " ELSE coalesce(" + json
                + " #>> '{}', 'null') = " + text + " END";
    }

    /** A superset of the matches: every term is among the resource's own words, or a related resource has one of them. */
    private void text(TextSearch search) {
        if (search.isNone() || search.terms().stream().anyMatch(term -> term.length() > MAX_WORD)) {
            return;
        }
        // tokens are letters and digits only, so the array literal needs no quoting
        String own = "words @> CAST(" + bind("{" + String.join(",", search.terms()) + "}") + " AS text[])";
        List<String> related = search.relatedTokens().entrySet().stream()
                .filter(entry -> search.terms().stream().anyMatch(entry.getValue()::contains))
                // keys are plan/id, and a plan holds no '/'
                .map(entry -> entry.getKey().substring(entry.getKey().indexOf('/') + 1))
                .distinct()
                .toList();
        and(related.isEmpty() ? own : "(" + own + " OR id IN (" + bind(related) + "))");
    }

    // ---- sort and page
    // ------------------------------------------------------------------------------------------------

    /** One ORDER BY expression with the expression of the continue token's value it is compared with. */
    private record Column(String expression, String after, boolean descending) {}

    private void page(ListQuery query, List<SortKey> sort) {
        StoreSupport.Cursor cursor = StoreSupport.cursor(query).orElse(null);
        List<Column> columns = new ArrayList<>();
        for (int i = 0; i < sort.size(); i++) {
            sortColumns(
                    columns,
                    sort.get(i),
                    cursor == null ? null : new Value(cursor.values().get(i)));
        }
        columns.add(new Column(
                "plan COLLATE \"C\"", cursor == null ? null : bind(cursor.key().plan()), false));
        columns.add(new Column(
                "id COLLATE \"C\"", cursor == null ? null : bind(cursor.key().id()), false));
        if (cursor != null) {
            List<String> any = new ArrayList<>();
            StringBuilder equalSoFar = new StringBuilder();
            for (Column column : columns) {
                any.add("(" + equalSoFar + column.expression() + (column.descending() ? " < " : " > ") + column.after()
                        + ")");
                equalSoFar
                        .append(column.expression())
                        .append(" = ")
                        .append(column.after())
                        .append(" AND ");
            }
            and("(" + String.join(" OR ", any) + ")");
        }
        order = columns.stream()
                .map(column -> column.expression() + (column.descending() ? " DESC" : ""))
                .collect(Collectors.joining(", ", " ORDER BY ", ""));
        if (query.limit() > 0) {
            order += " LIMIT " + bind(query.limit() + 1L);
        }
    }

    /** A sort value of the continue token; the node is null when the last item had none. */
    private record Value(JsonNode node) {}

    private void sortColumns(List<Column> columns, SortKey key, Value after) {
        String path = key.path();
        boolean descending = key.descending();
        String column = COLUMNS.get(path);
        if (column == null) {
            String field = PgExpressions.value(path);
            String bound = after == null
                    ? null
                    : "CAST("
                            + bindNullable(
                                    after.node() == null ? null : after.node().toString()) + " AS jsonb)";
            String text = PgExpressions.text(field);
            String afterText = bound == null ? null : PgExpressions.text(bound);
            columns.add(new Column(
                    PgExpressions.rank(field), bound == null ? null : PgExpressions.rank(bound), descending));
            columns.add(new Column(
                    PgExpressions.number(field), bound == null ? null : PgExpressions.number(bound), descending));
            columns.add(new Column(
                    PgExpressions.prefix(text),
                    afterText == null ? null : PgExpressions.prefix(afterText),
                    descending));
            columns.add(new Column(text, afterText, descending));
            return;
        }
        Kind kind = Selectors.systemKind(path).orElseThrow();
        JsonNode node = after == null ? null : after.node();
        switch (kind) {
            case TIME -> {
                String expression =
                        path.equals("expireTime") ? "coalesce(expire_time, CAST('infinity' AS timestamptz))" : column;
                String bound = null;
                if (after != null) {
                    // the token holds nanoseconds since the epoch
                    bound = node == null
                            ? "CAST('infinity' AS timestamptz)"
                            : bind(Selectors.instantOfSortValue(node).atOffset(ZoneOffset.UTC));
                }
                columns.add(new Column(expression, bound, descending));
            }
            case NUMBER -> columns.add(new Column(column, after == null ? null : bind(node.longValue()), descending));
            case TEXT ->
                columns.add(new Column(
                        column + " COLLATE \"C\"", after == null ? null : bind(node.stringValue()), descending));
        }
    }

    private static String operator(FieldOp op) {
        return switch (op) {
            case EQ -> "=";
            case NE -> "<>";
            case LT -> "<";
            case LE -> "<=";
            case GT -> ">";
            case GE -> ">=";
            case IN -> throw new IllegalStateException("'in' is written as equalities");
        };
    }
}
