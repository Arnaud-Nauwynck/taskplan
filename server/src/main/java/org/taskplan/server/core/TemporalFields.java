package org.taskplan.server.core;

import java.time.Duration;
import java.time.Instant;
import java.time.Period;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.function.Consumer;
import org.taskplan.server.core.ApiExceptions.InvalidException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * Checks the time fields of built-in types that the type schema can only match by pattern: a pattern accepts a date that
 * does not exist ({@code 2026-13-45T10:00:00Z}) and durations that the reader of the field cannot parse.
 *
 * <ul>
 *   <li>{@code task.notBefore} must be an instant;
 *   <li>{@code workspace-pool.idleTimeout} and {@code shutdownGracePeriod} are read by the server as exact durations:
 *       days and smaller units, no years, months or weeks;
 *   <li>{@code task.timeout} and {@code workspace-pool.runTimeout} are read by the runner, which also takes years, months
 *       and weeks.
 * </ul>
 *
 * <p>Only a field the write sets or changes is checked, so a resource stored with a bad value can still be written.
 */
public final class TemporalFields {

    private TemporalFields() {}

    /**
     * Checks the time fields of {@code body}, of a resource of {@code type}.
     *
     * @param previous the stored body, or null on create
     * @throws InvalidException {@code schema_violation} (422), with one error per bad field
     */
    public static void validate(String type, ObjectNode previous, ObjectNode body) {
        List<ApiException.FieldError> errors = new ArrayList<>();
        switch (type) {
            case "task" -> {
                check(errors, previous, body, "notBefore", "a date and time that exists", Instant::parse);
                check(errors, previous, body, "timeout", "a duration in range", TemporalFields::calendarDuration);
            }
            case "workspace-pool" -> {
                String exact = "a duration in days, hours, minutes and seconds";
                check(errors, previous, body, "idleTimeout", exact, Duration::parse);
                check(errors, previous, body, "shutdownGracePeriod", exact, Duration::parse);
                check(errors, previous, body, "runTimeout", "a duration in range", TemporalFields::calendarDuration);
            }
            default -> {
                // no time field to check
            }
        }
        if (!errors.isEmpty()) {
            throw new InvalidException(
                    ErrorCode.SCHEMA_VIOLATION, "the body of type '" + type + "' has an invalid time value", errors);
        }
    }

    private static void check(
            List<ApiException.FieldError> errors,
            ObjectNode previous,
            ObjectNode body,
            String field,
            String expected,
            Consumer<String> parser) {
        JsonNode value = body.get(field);
        if (value == null || !value.isString() || previous != null && Objects.equals(previous.get(field), value)) {
            return;
        }
        try {
            parser.accept(value.stringValue());
        } catch (DateTimeParseException e) {
            errors.add(new ApiException.FieldError("/" + field, "'" + value.stringValue() + "' is not " + expected));
        }
    }

    /** An ISO 8601 duration with a date part and a time part, parsed as the runner does (ShellExecutor). */
    private static void calendarDuration(String value) {
        int t = value.indexOf('T');
        String date = t < 0 ? value : value.substring(0, t);
        if (t >= 0) {
            Duration.parse("P" + value.substring(t));
        }
        if (!"P".equals(date)) {
            Period.parse(date);
        }
    }
}
