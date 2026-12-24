package org.taskplan.server.core;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.taskplan.server.core.ApiExceptions.InvalidException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;

/**
 * Query surface of list requests (PRD-technical.md, Paging and Selectors): label selectors in Kubernetes syntax, field
 * selectors over system fields and declared body fields, and sort keys. Parsing and evaluation live here so that every
 * backend and the watch filter share one definition.
 */
public final class Selectors {

    /** Kind of a system field: how its values compare. */
    public enum Kind {
        TEXT,
        NUMBER,
        TIME
    }

    /** System fields that field selectors and sort keys may name; {@code labels} is matched by label selectors. */
    private static final Map<String, Kind> SYSTEM = Map.of(
            "type", Kind.TEXT,
            "plan", Kind.TEXT,
            "id", Kind.TEXT,
            "version", Kind.NUMBER,
            "createdTime", Kind.TIME,
            "updatedTime", Kind.TIME,
            "createdBy", Kind.TEXT,
            "updatedBy", Kind.TEXT,
            "expireTime", Kind.TIME);

    private static final JsonNodeFactory NODES = JsonNodeFactory.instance;
    private static final Pattern KEY = Pattern.compile("[A-Za-z0-9]([-A-Za-z0-9_./]*[A-Za-z0-9])?");
    /** A label value: a Kubernetes-style value, or a canonical day id such as {@code 2026-12-22:7} (labels.task). */
    private static final Pattern VALUE =
            Pattern.compile("(?:([A-Za-z0-9]([-A-Za-z0-9_.]*[A-Za-z0-9])?)?|\\d{4}-\\d{2}-\\d{2}:\\d+)");

    private static final Pattern IN_CLAUSE = Pattern.compile("(\\S+)\\s+(in|notin)\\s*\\((.*)\\)");
    private static final Pattern EQUALITY_CLAUSE = Pattern.compile("([^=!\\s]+)\\s*(==|!=|=)\\s*(.*)");
    private static final Pattern FIELD_CLAUSE = Pattern.compile(
            "([A-Za-z][A-Za-z0-9_]*(?:\\.[A-Za-z][A-Za-z0-9_]*)*)(\\[\\])?\\s*(==|!=|<=|>=|=|<|>)\\s*(.*)");
    private static final Pattern PATH = Pattern.compile("[A-Za-z][A-Za-z0-9_]*(?:\\.[A-Za-z][A-Za-z0-9_]*)*(\\[\\])?");

    private Selectors() {}

    /** The kind of a system field, or empty when {@code path} is not one. */
    public static java.util.Optional<Kind> systemKind(String path) {
        return java.util.Optional.ofNullable(SYSTEM.get(path));
    }

    /** Names a field selector or sort key may use without declaring them: the system fields. */
    public static Set<String> systemFields() {
        return SYSTEM.keySet();
    }

    // ---- label selectors --------------------------------------------------------------------------------------------

    /** Operators of a label requirement. */
    public enum LabelOp {
        EXISTS,
        NOT_EXISTS,
        EQUALS,
        NOT_EQUALS,
        IN,
        NOT_IN
    }

    /**
     * One label requirement.
     *
     * @param key label key
     * @param op the operator
     * @param values the compared values: one for equality, the set for {@code in} and {@code notin}, none for existence
     */
    public record LabelRequirement(String key, LabelOp op, Set<String> values) {

        public LabelRequirement {
            values = Collections.unmodifiableSet(new TreeSet<>(values));
        }

        boolean matches(Map<String, String> labels) {
            String actual = labels.get(key);
            return switch (op) {
                case EXISTS -> actual != null;
                case NOT_EXISTS -> actual == null;
                case EQUALS -> actual != null && values.contains(actual);
                case NOT_EQUALS -> actual == null || !values.contains(actual);
                case IN -> actual != null && values.contains(actual);
                case NOT_IN -> actual == null || !values.contains(actual);
            };
        }
    }

    /**
     * A conjunction of label requirements: {@code a=b,!c,env in (x,y)}.
     *
     * @param requirements every requirement must hold
     */
    public record LabelSelector(List<LabelRequirement> requirements) {

        /** The selector that matches everything. */
        public static final LabelSelector NONE = new LabelSelector(List.of());

        public LabelSelector {
            requirements = List.copyOf(requirements);
        }

        /**
         * Parses Kubernetes label selector syntax: {@code key}, {@code !key}, {@code key=value}, {@code key==value},
         * {@code key!=value}, {@code key in (a,b)}, {@code key notin (a,b)}; commas join requirements with AND.
         *
         * @throws InvalidException {@code invalid} (400) for a malformed selector
         */
        public static LabelSelector parse(String text) {
            if (text == null || text.isBlank()) {
                return NONE;
            }
            List<LabelRequirement> out = new ArrayList<>();
            for (String clause : splitTopLevel(text)) {
                out.add(parseClause(clause.trim(), text));
            }
            return new LabelSelector(out);
        }

        /** The selector equal to every entry of {@code labels}: each key must have that value. */
        public static LabelSelector equalTo(Map<String, String> labels) {
            List<LabelRequirement> out = new ArrayList<>();
            labels.forEach((key, value) -> out.add(new LabelRequirement(key, LabelOp.EQUALS, Set.of(value))));
            return new LabelSelector(out);
        }

        /** True when {@code labels} satisfy every requirement. */
        public boolean matches(Map<String, String> labels) {
            for (LabelRequirement requirement : requirements) {
                if (!requirement.matches(labels)) {
                    return false;
                }
            }
            return true;
        }

        /** Canonical text, for query fingerprints. */
        public String canonical() {
            return requirements.toString();
        }

        private static LabelRequirement parseClause(String clause, String whole) {
            if (clause.isEmpty()) {
                throw invalidSelector("empty requirement", whole);
            }
            if (clause.startsWith("!")) {
                return new LabelRequirement(checkKey(clause.substring(1).trim(), whole), LabelOp.NOT_EXISTS, Set.of());
            }
            Matcher in = IN_CLAUSE.matcher(clause);
            if (in.matches()) {
                Set<String> values = new TreeSet<>();
                for (String value : in.group(3).split(",", -1)) {
                    values.add(checkValue(value.trim(), whole));
                }
                LabelOp op = in.group(2).equals("in") ? LabelOp.IN : LabelOp.NOT_IN;
                return new LabelRequirement(checkKey(in.group(1), whole), op, values);
            }
            Matcher equality = EQUALITY_CLAUSE.matcher(clause);
            if (equality.matches()) {
                LabelOp op = equality.group(2).equals("!=") ? LabelOp.NOT_EQUALS : LabelOp.EQUALS;
                return new LabelRequirement(
                        checkKey(equality.group(1), whole),
                        op,
                        Set.of(checkValue(equality.group(3).trim(), whole)));
            }
            return new LabelRequirement(checkKey(clause, whole), LabelOp.EXISTS, Set.of());
        }

        private static String checkKey(String key, String whole) {
            if (!KEY.matcher(key).matches()) {
                throw invalidSelector("'" + key + "' is not a valid label key", whole);
            }
            return key;
        }

        private static String checkValue(String value, String whole) {
            if (!VALUE.matcher(value).matches()) {
                throw invalidSelector("'" + value + "' is not a valid label value", whole);
            }
            return value;
        }
    }

    // ---- field selectors --------------------------------------------------------------------------------------------

    /** Comparison of a field requirement. */
    public enum FieldOp {
        EQ("=="),
        NE("!="),
        LT("<"),
        LE("<="),
        GT(">"),
        GE(">=");

        private final String symbol;

        FieldOp(String symbol) {
            this.symbol = symbol;
        }

        static FieldOp of(String symbol) {
            return switch (symbol) {
                case "=", "==" -> EQ;
                case "!=" -> NE;
                case "<" -> LT;
                case "<=" -> LE;
                case ">" -> GT;
                default -> GE;
            };
        }

        boolean test(int comparison) {
            return switch (this) {
                case EQ -> comparison == 0;
                case NE -> comparison != 0;
                case LT -> comparison < 0;
                case LE -> comparison <= 0;
                case GT -> comparison > 0;
                case GE -> comparison >= 0;
            };
        }
    }

    /**
     * One field requirement. {@code path} is a system field or a body path; an array-valued field matches when one of its
     * elements does, so {@code blockedBy=2026-12-19:3} is list membership.
     *
     * @param path the field path, without a trailing {@code []}
     * @param op the comparison
     * @param value the value, as text
     */
    public record FieldRequirement(String path, FieldOp op, String value) {

        public FieldRequirement {
            if (SYSTEM.get(path) == Kind.TIME) {
                parseInstant(value, path);
            }
        }

        /** True when {@code resource} satisfies the requirement; a missing field matches only {@code !=}. */
        public boolean matches(Resource resource) {
            if (SYSTEM.get(path) == Kind.TIME) {
                Instant actual = timeOf(resource, path);
                if (actual == null) {
                    return op == FieldOp.NE;
                }
                return op.test(actual.compareTo(parseInstant(value, path)));
            }
            JsonNode node = fieldValue(resource, path);
            if (node == null || node.isNull()) {
                return op == FieldOp.NE;
            }
            if (node.isArray()) {
                boolean any = false;
                for (JsonNode element : node) {
                    any |= textEquals(element, value);
                }
                return switch (op) {
                    case EQ -> any;
                    case NE -> !any;
                    default -> false;
                };
            }
            if (op == FieldOp.EQ) {
                return textEquals(node, value);
            }
            if (op == FieldOp.NE) {
                return !textEquals(node, value);
            }
            int comparison;
            if (node.isNumber()) {
                try {
                    comparison = node.decimalValue().compareTo(new BigDecimal(value));
                } catch (NumberFormatException e) {
                    return false;
                }
            } else if (node.isString()) {
                comparison = node.stringValue().compareTo(value);
            } else {
                return false;
            }
            return op.test(comparison);
        }

        String canonical() {
            return path + op.symbol + value;
        }
    }

    /**
     * A conjunction of field requirements.
     *
     * @param requirements every requirement must hold
     */
    public record FieldSelector(List<FieldRequirement> requirements) {

        /** The selector that matches everything. */
        public static final FieldSelector NONE = new FieldSelector(List.of());

        public FieldSelector {
            requirements = List.copyOf(requirements);
        }

        /**
         * Parses {@code path op value} clauses joined by commas, e.g. {@code status=started,priority>2}.
         *
         * @throws InvalidException {@code invalid} (400) for a malformed selector
         */
        public static FieldSelector parse(String text) {
            if (text == null || text.isBlank()) {
                return NONE;
            }
            List<FieldRequirement> out = new ArrayList<>();
            for (String clause : text.split(",", -1)) {
                Matcher matcher = FIELD_CLAUSE.matcher(clause.trim());
                if (!matcher.matches()) {
                    throw invalidSelector("'" + clause.trim() + "' is not a field requirement", text);
                }
                out.add(new FieldRequirement(
                        matcher.group(1),
                        FieldOp.of(matcher.group(3)),
                        matcher.group(4).trim()));
            }
            return new FieldSelector(out);
        }

        /** The selector equal to every entry of {@code fields}. */
        public static FieldSelector equalTo(Map<String, String> fields) {
            List<FieldRequirement> out = new ArrayList<>();
            fields.forEach((path, value) -> out.add(new FieldRequirement(path, FieldOp.EQ, value)));
            return new FieldSelector(out);
        }

        /** True when {@code resource} satisfies every requirement. */
        public boolean matches(Resource resource) {
            for (FieldRequirement requirement : requirements) {
                if (!requirement.matches(resource)) {
                    return false;
                }
            }
            return true;
        }

        /** Canonical text, for query fingerprints. */
        public String canonical() {
            return requirements.stream()
                    .map(FieldRequirement::canonical)
                    .toList()
                    .toString();
        }
    }

    // ---- sort -------------------------------------------------------------------------------------------------------

    /**
     * One sort key.
     *
     * @param path a system field or body path
     * @param descending true for {@code -path}
     */
    public record SortKey(String path, boolean descending) {

        /**
         * Parses a comma-separated list such as {@code priority,-createdTime}. A leading {@code -} sorts descending.
         *
         * @throws InvalidException {@code invalid} (400) for a malformed key
         */
        public static List<SortKey> parse(String text) {
            if (text == null || text.isBlank()) {
                return List.of();
            }
            List<SortKey> out = new ArrayList<>();
            for (String item : text.split(",", -1)) {
                String trimmed = item.trim();
                boolean descending = trimmed.startsWith("-");
                String path = descending ? trimmed.substring(1) : trimmed;
                if (!PATH.matcher(path).matches() || path.endsWith("[]")) {
                    throw invalidSelector("'" + trimmed + "' is not a sortable field", text);
                }
                out.add(new SortKey(path, descending));
            }
            return out;
        }
    }

    // ---- values -----------------------------------------------------------------------------------------------------

    /**
     * The value of {@code path} as JSON: system fields by their text or number, body fields as stored. Null when absent.
     */
    public static JsonNode fieldValue(Resource resource, String path) {
        if (SYSTEM.containsKey(path)) {
            return switch (path) {
                case "type" -> textNode(resource.type());
                case "plan" -> textNode(resource.plan());
                case "id" -> textNode(resource.id());
                case "version" -> numberNode(resource.version());
                case "createdTime" -> textNode(resource.createdTime().toString());
                case "updatedTime" -> textNode(resource.updatedTime().toString());
                case "createdBy" -> textNode(resource.createdBy());
                case "updatedBy" -> textNode(resource.updatedBy());
                default ->
                    resource.expireTime() == null
                            ? null
                            : textNode(resource.expireTime().toString());
            };
        }
        JsonNode node = resource.body();
        for (String segment : path.split("\\.")) {
            node = node == null ? null : node.get(segment);
        }
        return node;
    }

    /**
     * The value of {@code path} used to order resources: times and versions as numbers (so they compare by instant and
     * revision), everything else as {@link #fieldValue}. Null when absent.
     */
    public static JsonNode sortValue(Resource resource, String path) {
        if (SYSTEM.get(path) == Kind.TIME) {
            Instant time = timeOf(resource, path);
            return time == null ? null : NODES.numberNode(nanos(time));
        }
        return fieldValue(resource, path);
    }

    /**
     * Total order over sort values: booleans, numbers, strings, anything else by text, then null. A missing value so sorts
     * last ascending and, the order being reversed, first descending.
     */
    public static int compareValues(JsonNode a, JsonNode b) {
        int rank = Integer.compare(rank(a), rank(b));
        if (rank != 0) {
            return rank;
        }
        if (a == null || a.isNull()) {
            return 0;
        }
        if (a.isBoolean()) {
            return Boolean.compare(a.booleanValue(), b.booleanValue());
        }
        if (a.isNumber()) {
            return a.decimalValue().compareTo(b.decimalValue());
        }
        if (a.isString()) {
            return a.stringValue().compareTo(b.stringValue());
        }
        return a.toString().compareTo(b.toString());
    }

    /** The time of a system time field, or null when absent or not a time field. */
    static Instant timeOf(Resource resource, String path) {
        return switch (path) {
            case "createdTime" -> resource.createdTime();
            case "updatedTime" -> resource.updatedTime();
            case "expireTime" -> resource.expireTime();
            default -> null;
        };
    }

    private static final BigInteger NANOS_PER_SECOND = BigInteger.valueOf(1_000_000_000L);

    /**
     * Nanoseconds since the epoch: exact for every instant, and ordered like the instant. A long only holds them up to the
     * year 2262, and a stored time may be later.
     */
    static BigInteger nanos(Instant instant) {
        return BigInteger.valueOf(instant.getEpochSecond())
                .multiply(NANOS_PER_SECOND)
                .add(BigInteger.valueOf(instant.getNano()));
    }

    /** The instant of a time {@link #sortValue}, as a continue token carries it. */
    public static Instant instantOfSortValue(JsonNode value) {
        BigInteger[] parts = value.bigIntegerValue().divideAndRemainder(NANOS_PER_SECOND);
        // the remainder is negative before the epoch; ofEpochSecond normalizes it
        return Instant.ofEpochSecond(parts[0].longValueExact(), parts[1].longValue());
    }

    private static int rank(JsonNode node) {
        if (node == null || node.isNull()) {
            return 4;
        }
        if (node.isBoolean()) {
            return 0;
        }
        if (node.isNumber()) {
            return 1;
        }
        return node.isString() ? 2 : 3;
    }

    private static boolean textEquals(JsonNode node, String value) {
        return node.isString()
                ? node.stringValue().equals(value)
                : node.toString().equals(value);
    }

    private static Instant parseInstant(String value, String path) {
        try {
            return Instant.parse(value);
        } catch (java.time.format.DateTimeParseException e) {
            throw new InvalidException(
                    ErrorCode.INVALID,
                    "'" + path + "' compares with an ISO-8601 UTC time, got '" + value + "'",
                    List.of());
        }
    }

    private static JsonNode textNode(String text) {
        return NODES.stringNode(text);
    }

    private static JsonNode numberNode(long value) {
        return NODES.numberNode(value);
    }

    private static List<String> splitTopLevel(String text) {
        List<String> out = new ArrayList<>();
        int depth = 0;
        StringBuilder current = new StringBuilder();
        for (char c : text.toCharArray()) {
            if (c == '(') {
                depth++;
            } else if (c == ')') {
                depth--;
            }
            if (c == ',' && depth == 0) {
                out.add(current.toString());
                current.setLength(0);
            } else {
                current.append(c);
            }
        }
        out.add(current.toString());
        return out;
    }

    private static InvalidException invalidSelector(String detail, String selector) {
        return new InvalidException(ErrorCode.INVALID, "invalid selector '" + selector + "': " + detail, List.of());
    }
}
