package org.taskplan.cli.ids;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.LocalDate;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.taskplan.cli.client.ApiResult;
import org.taskplan.cli.client.ExitCodes;

class ShortIdsTest {

    private static final LocalDate TODAY = LocalDate.of(2026, 12, 19);

    static Stream<Arguments> forms() {
        return Stream.of(
                // PRD.md, Id scheme table, with today = 2026-12-19
                Arguments.of("2026-12-19:123", "2026-12-19:123"),
                Arguments.of(":123", "2026-12-19:123"),
                Arguments.of("123", "2026-12-19:123"),
                Arguments.of("d-0:5", "2026-12-19:5"),
                Arguments.of("d-1:40", "2026-12-18:40"),
                Arguments.of("d-7:7", "2026-12-12:7"),
                Arguments.of("05:12", "2026-12-05:12"),
                Arguments.of("03-05:12", "2026-03-05:12"),
                Arguments.of("2025-12-05:12", "2025-12-05:12"),
                Arguments.of("  :9  ", "2026-12-19:9"));
    }

    @ParameterizedTest(name = "{0} -> {1}")
    @MethodSource("forms")
    void expandsEveryPrdForm(String input, String canonical) {
        assertThat(ShortIds.expand(input, TODAY)).isEqualTo(canonical);
    }

    @Test
    void dayOffsetCrossesMonthAndYearBoundaries() {
        LocalDate newYear = LocalDate.of(2027, 1, 2);
        assertThat(ShortIds.expand("d-2:1", newYear)).isEqualTo("2026-12-31:1");
        assertThat(ShortIds.expand("d-365:1", newYear)).isEqualTo("2026-01-02:1");
        assertThat(ShortIds.expand("d-1:1", LocalDate.of(2026, 3, 1))).isEqualTo("2026-02-28:1");
    }

    @Test
    void leapDayIsHandledInLeapYears() {
        LocalDate leapYear = LocalDate.of(2028, 3, 10);
        assertThat(ShortIds.expand("02-29:4", leapYear)).isEqualTo("2028-02-29:4");
        assertThat(ShortIds.expand("d-10:4", leapYear)).isEqualTo("2028-02-29:4");
    }

    @Test
    void impossibleDatesAreRejected() {
        assertThatThrownBy(() -> ShortIds.expand("02-29:4", LocalDate.of(2026, 3, 1)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("no such date");
        assertThatThrownBy(() -> ShortIds.expand("2026-02-30:1", TODAY)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ShortIds.expand("13-01:1", TODAY)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ShortIds.expand("12-32:1", TODAY)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ShortIds.expand("32:1", TODAY)).isInstanceOf(IllegalArgumentException.class);
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "",
                " ",
                "abc",
                "d-x:1",
                "d-1",
                "2026-12-19",
                ":",
                "2026-12-19:",
                "12:",
                "d-99999999999999999999:1",
                "+5"
            })
    void malformedInputsAreRejected(String input) {
        assertThatThrownBy(() -> ShortIds.expand(input, TODAY)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void nullIsRejected() {
        assertThatThrownBy(() -> ShortIds.expand(null, TODAY)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void invalidFormIsExitFiveWithProblemJson() {
        IllegalArgumentException error = catchIllegal(() -> ShortIds.expand("banana", TODAY));

        ApiResult problem = ShortIds.invalidProblem(error);

        assertThat(ExitCodes.of(problem, false)).isEqualTo(ExitCodes.INVALID_INPUT);
        assertThat(problem.body()).contains("\"code\":\"invalid-id\"").contains("banana");
    }

    @Test
    void canonicalCheck() {
        assertThat(ShortIds.isCanonical("2026-12-19:123")).isTrue();
        assertThat(ShortIds.isCanonical(":123")).isFalse();
        assertThat(ShortIds.isCanonical(null)).isFalse();
    }

    private static IllegalArgumentException catchIllegal(Runnable r) {
        try {
            r.run();
        } catch (IllegalArgumentException e) {
            return e;
        }
        throw new AssertionError("expected IllegalArgumentException");
    }
}
