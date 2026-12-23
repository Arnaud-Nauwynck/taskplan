package org.taskplan.cli.trace;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Map;
import org.junit.jupiter.api.Test;

class TraceContextTest {

    private static final String TRACE = "4bf92f3577b34da6a3ce929d0e0e4736";
    private static final String SPAN = "00f067aa0ba902b7";

    @Test
    void parsesW3CTraceparent() {
        TraceContext context = TraceContext.parse("00-" + TRACE + "-" + SPAN + "-01");

        assertThat(context.traceId()).isEqualTo(TRACE);
        assertThat(context.spanId()).isEqualTo(SPAN);
        assertThat(context.sampled()).isTrue();
        assertThat(context.toHeader()).isEqualTo("00-" + TRACE + "-" + SPAN + "-01");
    }

    @Test
    void sampledFlagIsTheLowBit() {
        assertThat(TraceContext.parse("00-" + TRACE + "-" + SPAN + "-00").sampled())
                .isFalse();
        assertThat(TraceContext.parse("00-" + TRACE + "-" + SPAN + "-03").sampled())
                .isTrue();
    }

    @Test
    void ignoresMissingMalformedOrInvalidHeaders() {
        assertThat(TraceContext.parse(null)).isNull();
        assertThat(TraceContext.parse("")).isNull();
        assertThat(TraceContext.parse("garbage")).isNull();
        // Upper-case hex is not the W3C form.
        assertThat(TraceContext.parse("00-" + TRACE.toUpperCase() + "-" + SPAN + "-01"))
                .isNull();
        // Another version is not understood.
        assertThat(TraceContext.parse("01-" + TRACE + "-" + SPAN + "-01")).isNull();
        // All-zero ids are invalid.
        assertThat(TraceContext.parse("00-" + "0".repeat(32) + "-" + SPAN + "-01"))
                .isNull();
        assertThat(TraceContext.parse("00-" + TRACE + "-" + "0".repeat(16) + "-01"))
                .isNull();
    }

    @Test
    void fromEnvReadsTraceparentVariable() {
        assertThat(TraceContext.fromEnv(Map.of())).isNull();
        assertThat(TraceContext.fromEnv(Map.of("TRACEPARENT", "00-" + TRACE + "-" + SPAN + "-01"))
                        .traceId())
                .isEqualTo(TRACE);
    }

    @Test
    void newRootHasRandomNonZeroIdsOfTheRightSize() {
        TraceContext first = TraceContext.newRoot(true);
        TraceContext second = TraceContext.newRoot(true);

        assertThat(first.traceId()).hasSize(32).matches("[0-9a-f]{32}").isNotEqualTo(second.traceId());
        assertThat(first.spanId()).hasSize(16).matches("[0-9a-f]{16}");
        assertThat(first.sampled()).isTrue();
        assertThat(TraceContext.parse(first.toHeader())).isEqualTo(first);
    }

    @Test
    void childKeepsTheTraceAndChangesTheSpan() {
        TraceContext parent = TraceContext.parse("00-" + TRACE + "-" + SPAN + "-00");

        TraceContext child = parent.child();

        assertThat(child.traceId()).isEqualTo(TRACE);
        assertThat(child.spanId()).isNotEqualTo(SPAN);
        assertThat(child.sampled()).isFalse();
    }

    @Test
    void constructorRejectsInvalidIds() {
        assertThatThrownBy(() -> new TraceContext("abc", SPAN, true)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new TraceContext(TRACE, "0".repeat(16), true))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
