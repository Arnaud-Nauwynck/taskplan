package org.taskplan.server.core;

import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.time.temporal.TemporalAdjusters;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.taskplan.server.core.ApiExceptions.InvalidException;
import tools.jackson.databind.JsonNode;

/**
 * Count aggregation for dashboards (PRD.md, Query surface: Aggregation). Counts resources by the values of up to two
 * {@code groupBy} fields and, optionally, by a time bucket of {@code timeField} in UTC. Selection (labels, fields, {@code q})
 * happens before this, on the caller's list; this class only groups what it is given.
 */
public final class Aggregation {

    /** Most {@code groupBy} fields a request may name. */
    public static final int MAX_GROUP_BY = 2;

    /** Most buckets (distinct group and time combinations) one response may carry. */
    public static final int MAX_BUCKETS = 1000;

    /** Time bucket width, in UTC. */
    public enum Bucket {
        HOUR,
        DAY,
        WEEK,
        MONTH;

        /** The bucket named by a query value ({@code hour}, {@code day}, {@code week} or {@code month}). */
        public static Bucket parse(String text) {
            return switch (text.strip().toLowerCase(Locale.ROOT)) {
                case "hour" -> HOUR;
                case "day" -> DAY;
                case "week" -> WEEK;
                case "month" -> MONTH;
                default -> throw new InvalidException("bucket must be one of hour, day, week, month, got " + text);
            };
        }

        /** The start of the bucket that holds {@code time}: an ISO instant for hours, a UTC date otherwise. */
        String startOf(Instant time) {
            if (this == HOUR) {
                return time.truncatedTo(ChronoUnit.HOURS).toString();
            }
            LocalDate day = time.atOffset(ZoneOffset.UTC).toLocalDate();
            return switch (this) {
                case DAY -> day.toString();
                case WEEK ->
                    day.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY)).toString();
                case MONTH -> day.withDayOfMonth(1).toString();
                case HOUR -> throw new AssertionError("handled above");
            };
        }
    }

    private Aggregation() {}

    /**
     * A validated aggregation request.
     *
     * @param groupBy fields to group by, in order; system fields or declared indexed fields (checked by the caller)
     * @param bucket time bucket, or null for no time dimension
     * @param timeField {@code createdTime} or {@code updatedTime}: the field the bucket and the {@code from}/{@code to}
     *     range apply to
     * @param from first instant included on {@code timeField}, or null
     * @param to first instant excluded on {@code timeField}, or null
     */
    public record Request(List<String> groupBy, Bucket bucket, String timeField, Instant from, Instant to) {

        public Request {
            groupBy = List.copyOf(groupBy);
            timeField = timeField == null ? "createdTime" : timeField;
            if (!"createdTime".equals(timeField) && !"updatedTime".equals(timeField)) {
                throw new InvalidException("timeField must be createdTime or updatedTime, got " + timeField);
            }
            if (groupBy.size() > MAX_GROUP_BY) {
                throw new InvalidException(
                        "query-too-large: at most " + MAX_GROUP_BY + " groupBy fields, got " + groupBy.size());
            }
            if (from != null && to != null && !from.isBefore(to)) {
                throw new InvalidException("from must be before to");
            }
        }

        /**
         * Parses the query values. {@code groupBy} is comma-separated; {@code from} and {@code to} are an ISO instant or a
         * UTC date ({@code 2026-12-19}, meaning its start).
         */
        public static Request parse(String groupBy, String bucket, String timeField, String from, String to) {
            List<String> fields = new ArrayList<>();
            if (groupBy != null && !groupBy.isBlank()) {
                for (String field : groupBy.split(",")) {
                    String path = field.strip();
                    if (path.isEmpty()) {
                        throw new InvalidException("groupBy has an empty field name");
                    }
                    fields.add(path);
                }
            }
            return new Request(
                    fields,
                    bucket == null || bucket.isBlank() ? null : Bucket.parse(bucket),
                    timeField == null || timeField.isBlank() ? null : timeField.strip(),
                    instantOf(from, "from"),
                    instantOf(to, "to"));
        }

        private static Instant instantOf(String text, String name) {
            if (text == null || text.isBlank()) {
                return null;
            }
            String value = text.strip();
            try {
                return value.length() == 10
                        ? LocalDate.parse(value).atStartOfDay(ZoneOffset.UTC).toInstant()
                        : Instant.parse(value);
            } catch (RuntimeException e) {
                throw new InvalidException(name + " must be an ISO instant or a date (YYYY-MM-DD), got " + text);
            }
        }
    }

    /**
     * One count.
     *
     * @param groupBy the value of each {@code groupBy} field (null when the resource lacks it), by field name
     * @param time the start of the time bucket, or null when the request has no bucket
     * @param count resources with these values
     */
    public record Count(Map<String, JsonNode> groupBy, String time, long count) {}

    /**
     * The counts, ordered by their group values, then by time.
     *
     * @param counts one entry per combination that occurs
     */
    public record Result(List<Count> counts) {

        public Result {
            counts = List.copyOf(counts);
        }
    }

    /**
     * Counts {@code items} by the request's grouping.
     *
     * @throws InvalidException {@code too-many-buckets} when the combinations exceed {@link #MAX_BUCKETS}
     */
    public static Result count(Request request, Collection<Resource> items) {
        Map<List<Object>, Long> counts = new LinkedHashMap<>();
        Map<List<Object>, Map<String, JsonNode>> groupValues = new LinkedHashMap<>();
        for (Resource resource : items) {
            Instant time = Selectors.timeOf(resource, request.timeField());
            if ((request.from() != null || request.to() != null)
                    && (time == null
                            || (request.from() != null && time.isBefore(request.from()))
                            || (request.to() != null && !time.isBefore(request.to())))) {
                continue;
            }
            Map<String, JsonNode> groupBy = new LinkedHashMap<>();
            for (String path : request.groupBy()) {
                groupBy.put(path, Selectors.fieldValue(resource, path));
            }
            String bucketStart = null;
            if (request.bucket() != null) {
                bucketStart = time == null ? null : request.bucket().startOf(time);
                if (bucketStart == null) {
                    continue;
                }
            }
            List<Object> key = new ArrayList<>();
            key.add(bucketStart);
            key.addAll(groupBy.values());
            counts.merge(key, 1L, Long::sum);
            groupValues.putIfAbsent(key, groupBy);
            if (counts.size() > MAX_BUCKETS) {
                throw new InvalidException("too-many-buckets: more than " + MAX_BUCKETS
                        + " buckets; narrow the filter or use a wider bucket");
            }
        }
        List<Count> out = new ArrayList<>();
        for (Map.Entry<List<Object>, Long> entry : counts.entrySet()) {
            out.add(new Count(
                    groupValues.get(entry.getKey()), (String) entry.getKey().getFirst(), entry.getValue()));
        }
        out.sort((a, b) -> compare(a, b, request.groupBy()));
        return new Result(out);
    }

    private static int compare(Count a, Count b, List<String> fields) {
        for (String field : fields) {
            int c = Selectors.compareValues(a.groupBy().get(field), b.groupBy().get(field));
            if (c != 0) {
                return c;
            }
        }
        return Comparator.nullsFirst(String::compareTo).compare(a.time(), b.time());
    }
}
