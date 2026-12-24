package org.taskplan.server.core;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.taskplan.server.core.ApiExceptions.InvalidException;
import org.taskplan.server.core.SelectorTokens.Token;
import org.taskplan.server.core.SelectorTokens.Type;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;

/**
 * Query surface of list requests (PRD-technical.md, Paging and Selectors): label selectors in Kubernetes syntax, field
 * selectors over system fields and declared body fields, and sort keys. Parsing and evaluation live here so that every
 * backend and the watch filter share one definition.
 */
public final class Selectors {

    /** How the values of a field compare. */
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

    /** A field value that needs no quotes. */
    private static final Pattern BARE = Pattern.compile("[\\p{L}\\p{N}._:\\-@/]+");

    private static final Pattern FIELD_PATH =
            Pattern.compile("([A-Za-z][A-Za-z0-9_]*(?:\\.[A-Za-z][A-Za-z0-9_]*)*)(\\[\\])?");
    private static final Pattern PATH = Pattern.compile("[A-Za-z][A-Za-z0-9_]*(?:\\.[A-Za-z][A-Za-z0-9_]*)*(\\[\\])?");
    /** Largest decimal exponent compared as a number; PostgreSQL numeric refuses very large ones. */
    private static final int MAX_EXPONENT = 1_000;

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
            SelectorTokens tokens = new SelectorTokens(text);
            List<LabelRequirement> out = new ArrayList<>();
            do {
                out.add(parseRequirement(tokens));
            } while (tokens.another());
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

        private static LabelRequirement parseRequirement(SelectorTokens tokens) {
            if (tokens.take(Type.NOT)) {
                return new LabelRequirement(key(tokens), LabelOp.NOT_EXISTS, Set.of());
            }
            String key = key(tokens);
            Token operator = tokens.peek();
            if (operator.type() == Type.OPERATOR) {
                tokens.next();
                LabelOp op = switch (operator.text()) {
                    case "=", "==" -> LabelOp.EQUALS;
                    case "!=" -> LabelOp.NOT_EQUALS;
                    default -> throw tokens.error("'" + operator.text() + "' does not apply to labels", operator);
                };
                return new LabelRequirement(key, op, Set.of(value(tokens)));
            }
            if (operator.type() == Type.WORD
                    && (operator.text().equals("in") || operator.text().equals("notin"))) {
                tokens.next();
                if (!tokens.take(Type.OPEN)) {
                    throw tokens.error("expected '('", tokens.peek());
                }
                Set<String> values = new TreeSet<>();
                do {
                    values.add(value(tokens));
                } while (tokens.take(Type.COMMA));
                if (!tokens.take(Type.CLOSE)) {
                    throw tokens.error("expected ')'", tokens.peek());
                }
                return new LabelRequirement(key, operator.text().equals("in") ? LabelOp.IN : LabelOp.NOT_IN, values);
            }
            return new LabelRequirement(key, LabelOp.EXISTS, Set.of());
        }

        private static String key(SelectorTokens tokens) {
            Token token = tokens.next();
            if (token.type() != Type.WORD || !KEY.matcher(token.text()).matches()) {
                throw tokens.error("'" + token.text() + "' is not a valid label key", token);
            }
            return token.text();
        }

        /** The label value that follows; it may be empty. */
        private static String value(SelectorTokens tokens) {
            Token token = tokens.peek();
            String value = token.isValue() ? tokens.next().text() : "";
            if (!VALUE.matcher(value).matches()) {
                throw tokens.error("'" + value + "' is not a valid label value", token);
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
        GE(">="),
        IN(" in ");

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

        /** True for the ordering operators, which apply to numbers and dates only. */
        public boolean isRange() {
            return this == LT || this == LE || this == GT || this == GE;
        }

        boolean test(int comparison) {
            return switch (this) {
                case EQ, IN -> comparison == 0;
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
     * @param values the compared values, as text: the set for {@code in}, else one
     * @param kind how the field compares, from the system fields or the type's schema; null for a body field whose type
     *     is not known ({@link FieldSelector#typedBy})
     */
    public record FieldRequirement(String path, FieldOp op, List<String> values, Kind kind) {

        /** @throws InvalidException {@code invalid} (400) when the operator or a value does not fit the kind */
        public FieldRequirement {
            values = values.stream().distinct().sorted().toList();
            if (values.isEmpty() || op != FieldOp.IN && values.size() > 1) {
                throw new IllegalArgumentException("operator " + op + " with values " + values);
            }
            kind = SYSTEM.getOrDefault(path, kind);
            if (op.isRange() && kind == Kind.TEXT) {
                throw new InvalidException(
                        ErrorCode.INVALID,
                        "'" + path + "' is neither a number nor a date, so '" + op.symbol + "' does not apply",
                        List.of());
            }
            if (kind == Kind.TIME) {
                for (String value : values) {
                    parseInstant(value, path);
                }
            }
            if (op.isRange() && kind == Kind.NUMBER && number(values.getFirst()) == null) {
                throw new InvalidException(
                        ErrorCode.INVALID,
                        "'" + path + "' compares with a number, got '" + values.getFirst() + "'",
                        List.of());
            }
        }

        /** A requirement with one value, on a field whose type is not known. */
        public FieldRequirement(String path, FieldOp op, String value) {
            this(path, op, List.of(value), null);
        }

        /** The value of a single-valued operator; the first one of {@code in}. */
        public String value() {
            return values.getFirst();
        }

        /**
         * How a range operator compares: by the field's kind, or, when that is not known, by what the value is. Text is
         * never ordered, so null means nothing matches.
         */
        public Kind rangeKind() {
            if (kind != null) {
                return kind;
            }
            if (number(value()) != null) {
                return Kind.NUMBER;
            }
            return instant(value()) != null ? Kind.TIME : null;
        }

        /** True when {@code resource} satisfies the requirement; a missing field matches only {@code !=}. */
        public boolean matches(Resource resource) {
            if (SYSTEM.get(path) == Kind.TIME) {
                Instant actual = timeOf(resource, path);
                if (actual == null) {
                    return op == FieldOp.NE;
                }
                if (op.isRange()) {
                    return op.test(actual.compareTo(parseInstant(value(), path)));
                }
                boolean any = values.stream().anyMatch(value -> actual.equals(parseInstant(value, path)));
                return any != (op == FieldOp.NE);
            }
            JsonNode node = fieldValue(resource, path);
            if (node == null || node.isNull()) {
                return op == FieldOp.NE;
            }
            if (op.isRange()) {
                return inRange(node);
            }
            boolean any = false;
            if (node.isArray()) {
                for (JsonNode element : node) {
                    any |= equalsAny(element);
                }
            } else {
                any = equalsAny(node);
            }
            return any != (op == FieldOp.NE);
        }

        private boolean inRange(JsonNode node) {
            Kind compared = rangeKind();
            if (compared == Kind.NUMBER && node.isNumber()) {
                return op.test(node.decimalValue().compareTo(number(value())));
            }
            if (compared == Kind.TIME && node.isString()) {
                Instant actual = instant(node.stringValue());
                return actual != null && op.test(actual.compareTo(parseInstant(value(), path)));
            }
            return false;
        }

        /** Numbers are equal by value and dates by instant; everything else by its text. */
        private boolean equalsAny(JsonNode node) {
            for (String value : values) {
                if (kind == Kind.TIME) {
                    if (node.isString() && parseInstant(value, path).equals(instant(node.stringValue()))) {
                        return true;
                    }
                } else if (node.isNumber()) {
                    BigDecimal number = number(value);
                    if (number != null && node.decimalValue().compareTo(number) == 0) {
                        return true;
                    }
                } else if (textEquals(node, value)) {
                    return true;
                }
            }
            return false;
        }

        String canonical() {
            String compared = values.stream().map(Selectors::quote).collect(Collectors.joining(","));
            return path + op.symbol + (op == FieldOp.IN ? "(" + compared + ")" : compared);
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
         * Parses {@code path op value} and {@code path in (a,b)} requirements joined by commas, e.g.
         * {@code status in (unstarted,started),priority<=2}. A value with other characters than letters, digits and
         * {@code . _ : - @ /} is double-quoted.
         *
         * @throws InvalidException {@code invalid} (400) for a malformed selector
         */
        public static FieldSelector parse(String text) {
            if (text == null || text.isBlank()) {
                return NONE;
            }
            SelectorTokens tokens = new SelectorTokens(text);
            List<FieldRequirement> out = new ArrayList<>();
            do {
                out.add(parseRequirement(tokens));
            } while (tokens.another());
            return new FieldSelector(out);
        }

        /** The selector equal to every entry of {@code fields}. */
        public static FieldSelector equalTo(Map<String, String> fields) {
            List<FieldRequirement> out = new ArrayList<>();
            fields.forEach((path, value) -> out.add(new FieldRequirement(path, FieldOp.EQ, value)));
            return new FieldSelector(out);
        }

        /**
         * This selector with every body field compared as the schema of {@code definition} types it.
         *
         * @throws InvalidException {@code invalid} (400) for a range operator on a field that is neither a number nor a
         *     date, or a value that does not fit the field
         */
        public FieldSelector typedBy(TypeDefinition definition) {
            return new FieldSelector(requirements.stream()
                    .map(requirement -> new FieldRequirement(
                            requirement.path(),
                            requirement.op(),
                            requirement.values(),
                            definition.fieldKind(requirement.path())))
                    .toList());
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

        private static FieldRequirement parseRequirement(SelectorTokens tokens) {
            Token field = tokens.next();
            Matcher path = FIELD_PATH.matcher(field.text());
            if (field.type() != Type.WORD || !path.matches()) {
                throw tokens.error("'" + field.text() + "' is not a field", field);
            }
            Token operator = tokens.next();
            if (operator.type() == Type.OPERATOR) {
                String value = tokens.peek().isValue() ? value(tokens) : "";
                return new FieldRequirement(path.group(1), FieldOp.of(operator.text()), value);
            }
            if (operator.type() != Type.WORD || !operator.text().equals("in") || !tokens.take(Type.OPEN)) {
                throw tokens.error("expected an operator or 'in ('", operator);
            }
            List<String> values = new ArrayList<>();
            do {
                if (!tokens.peek().isValue()) {
                    throw tokens.error("expected a value", tokens.peek());
                }
                values.add(value(tokens));
            } while (tokens.take(Type.COMMA));
            if (!tokens.take(Type.CLOSE)) {
                throw tokens.error("expected ')'", tokens.peek());
            }
            return new FieldRequirement(path.group(1), FieldOp.IN, values, null);
        }

        private static String value(SelectorTokens tokens) {
            Token token = tokens.next();
            if (token.type() == Type.WORD && !BARE.matcher(token.text()).matches()) {
                throw tokens.error("'" + token.text() + "' must be double-quoted", token);
            }
            return token.text();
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
                    throw new InvalidException(
                            ErrorCode.INVALID,
                            "invalid selector '" + text + "': '" + trimmed + "' is not a sortable field",
                            List.of());
                }
                out.add(new SortKey(path, descending));
            }
            return out;
        }
    }

    // ---- values -----------------------------------------------------------------------------------------------------

    /** {@code value} as it is written in a field selector: bare when it can be, else double-quoted. */
    public static String quote(String value) {
        return BARE.matcher(value).matches()
                ? value
                : "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
    }

    /** {@code value} as a number a selector compares, or null when it is not one. */
    public static BigDecimal number(String value) {
        try {
            BigDecimal number = new BigDecimal(value);
            boolean tooLarge = Math.abs((long) number.scale()) > MAX_EXPONENT
                    || (long) number.precision() - number.scale() > MAX_EXPONENT;
            return tooLarge ? null : number;
        } catch (NumberFormatException e) {
            return null;
        }
    }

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

    private static Instant instant(String value) {
        try {
            return Instant.parse(value);
        } catch (DateTimeParseException e) {
            return null;
        }
    }

    private static Instant parseInstant(String value, String path) {
        Instant instant = instant(value);
        if (instant == null) {
            throw new InvalidException(
                    ErrorCode.INVALID, "'" + path + "' compares with an ISO-8601 time, got '" + value + "'", List.of());
        }
        return instant;
    }

    private static JsonNode textNode(String text) {
        return NODES.stringNode(text);
    }

    private static JsonNode numberNode(long value) {
        return NODES.numberNode(value);
    }
}
