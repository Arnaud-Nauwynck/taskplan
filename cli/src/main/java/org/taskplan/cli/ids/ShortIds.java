package org.taskplan.cli.ids;

import java.time.DateTimeException;
import java.time.LocalDate;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.taskplan.cli.client.ApiResult;

/**
 * Expands the short id forms of PRD.md, Id scheme, to the canonical {@code yyyy-mm-dd:N} form the API takes.
 *
 * <table>
 *   <caption>Accepted inputs, with today = 2026-12-19</caption>
 *   <tr><td>{@code 2026-12-19:123}</td><td>canonical, unchanged</td></tr>
 *   <tr><td>{@code :123}, {@code 123}</td><td>today: {@code 2026-12-19:123}</td></tr>
 *   <tr><td>{@code d-1:40}</td><td>N days ago: {@code 2026-12-18:40}</td></tr>
 *   <tr><td>{@code 05:12}</td><td>day 05 of this month: {@code 2026-12-05:12}</td></tr>
 *   <tr><td>{@code 03-05:12}</td><td>March 5 of this year: {@code 2026-03-05:12}</td></tr>
 * </table>
 *
 * <p>Only the day part is expanded: the counter {@code N} is kept as typed. A form that names a date that does not exist
 * (for example {@code 02-29} in a year without a leap day) is rejected.
 */
public final class ShortIds {

    private static final Pattern CANONICAL = Pattern.compile("(\\d{4}-\\d{2}-\\d{2}):(\\d+)");
    private static final Pattern TODAY = Pattern.compile(":?(\\d+)");
    private static final Pattern DAYS_AGO = Pattern.compile("d-(\\d+):(\\d+)");
    private static final Pattern DAY_OF_MONTH = Pattern.compile("(\\d{2}):(\\d+)");
    private static final Pattern MONTH_AND_DAY = Pattern.compile("(\\d{2})-(\\d{2}):(\\d+)");

    private ShortIds() {}

    /**
     * The canonical form of {@code input}, relative to {@code today}.
     *
     * @throws IllegalArgumentException when the input is not a valid id form or names a date that does not exist
     */
    public static String expand(String input, LocalDate today) {
        if (input == null) {
            throw new IllegalArgumentException("id is missing");
        }
        String id = input.strip();
        Matcher m;
        if ((m = CANONICAL.matcher(id)).matches()) {
            date(m.group(1));
            return id;
        }
        if ((m = TODAY.matcher(id)).matches()) {
            return canonical(today, m.group(1));
        }
        if ((m = DAYS_AGO.matcher(id)).matches()) {
            return canonical(minusDays(today, m.group(1)), m.group(2));
        }
        if ((m = MONTH_AND_DAY.matcher(id)).matches()) {
            return canonical(
                    date(today.getYear(), Integer.parseInt(m.group(1)), Integer.parseInt(m.group(2))), m.group(3));
        }
        if ((m = DAY_OF_MONTH.matcher(id)).matches()) {
            return canonical(date(today.getYear(), today.getMonthValue(), Integer.parseInt(m.group(1))), m.group(2));
        }
        throw new IllegalArgumentException(
                "not an id: '" + input + "' (expected yyyy-mm-dd:N, :N, d-K:N, MM:N or MM-DD:N)");
    }

    /**
     * The result for an invalid id argument: a problem document with code {@code invalid-id}, which maps to exit code 5
     * (PRD.md, Exit codes).
     */
    public static ApiResult invalidProblem(IllegalArgumentException e) {
        return ApiResult.localProblem(400, 400, "invalid-id", "Invalid id", e.getMessage());
    }

    /** True when {@code input} is already in canonical form. */
    public static boolean isCanonical(String input) {
        return input != null && CANONICAL.matcher(input.strip()).matches();
    }

    private static String canonical(LocalDate day, String counter) {
        return day + ":" + counter;
    }

    private static LocalDate minusDays(LocalDate today, String days) {
        try {
            return today.minusDays(Long.parseLong(days));
        } catch (NumberFormatException | DateTimeException e) {
            throw new IllegalArgumentException("day offset out of range: d-" + days);
        }
    }

    private static LocalDate date(String iso) {
        try {
            return LocalDate.parse(iso);
        } catch (DateTimeException e) {
            throw new IllegalArgumentException("no such date: " + iso);
        }
    }

    private static LocalDate date(int year, int month, int day) {
        try {
            return LocalDate.of(year, month, day);
        } catch (DateTimeException e) {
            throw new IllegalArgumentException("no such date: " + String.format("%04d-%02d-%02d", year, month, day));
        }
    }
}
