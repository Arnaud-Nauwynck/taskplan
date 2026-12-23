package org.taskplan.cli.trace;

import java.security.SecureRandom;
import java.util.HexFormat;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * A W3C trace context (version {@code 00}): the trace id, the id of the span that a request or child process belongs to,
 * and the sampled flag. Its text form is the {@code traceparent} header, also passed as the {@value #ENV} environment
 * variable to child processes (the executors of a taskrun).
 *
 * @param traceId 32 lowercase hex digits, not all zero
 * @param spanId 16 lowercase hex digits, not all zero
 * @param sampled whether spans of this trace are exported
 */
public record TraceContext(String traceId, String spanId, boolean sampled) {

    /** Environment variable carrying the trace context of the caller ({@code TRACEPARENT}). */
    public static final String ENV = "TRACEPARENT";

    /** HTTP header carrying the context to the server (W3C trace context). */
    public static final String HEADER = "traceparent";

    private static final Pattern TRACEPARENT = Pattern.compile("00-([0-9a-f]{32})-([0-9a-f]{16})-([0-9a-f]{2})");
    private static final String ZERO_TRACE = "0".repeat(32);
    private static final String ZERO_SPAN = "0".repeat(16);
    private static final SecureRandom RANDOM = new SecureRandom();

    public TraceContext {
        if (!isValid(traceId, 32) || !isValid(spanId, 16)) {
            throw new IllegalArgumentException("invalid trace context: " + traceId + "/" + spanId);
        }
    }

    /**
     * The context of a {@code traceparent} header, or null when the header is missing, malformed, of another version, or has
     * an all-zero trace or span id (the W3C rules: such a header is ignored).
     */
    public static TraceContext parse(String traceparent) {
        if (traceparent == null) {
            return null;
        }
        Matcher matcher = TRACEPARENT.matcher(traceparent.strip());
        if (!matcher.matches()) {
            return null;
        }
        String traceId = matcher.group(1);
        String spanId = matcher.group(2);
        if (ZERO_TRACE.equals(traceId) || ZERO_SPAN.equals(spanId)) {
            return null;
        }
        boolean sampled = (Integer.parseInt(matcher.group(3), 16) & 1) == 1;
        return new TraceContext(traceId, spanId, sampled);
    }

    /** The context from {@link #ENV} in {@code env}, or null when it is unset or invalid. */
    public static TraceContext fromEnv(Map<String, String> env) {
        return parse(env.get(ENV));
    }

    /** A new trace with a random id, and a span id of its own. */
    public static TraceContext newRoot(boolean sampled) {
        return new TraceContext(randomHex(16), randomHex(8), sampled);
    }

    /** A new span of the same trace, as the context of a child operation. */
    public TraceContext child() {
        return new TraceContext(traceId, randomHex(8), sampled);
    }

    /** The {@code traceparent} header value of this context. */
    public String toHeader() {
        return "00-" + traceId + "-" + spanId + "-" + (sampled ? "01" : "00");
    }

    private static boolean isValid(String hex, int digits) {
        return hex != null
                && hex.length() == digits
                && !hex.chars().allMatch(c -> c == '0')
                && hex.chars().allMatch(c -> (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f'));
    }

    /** Random hex of {@code bytes} bytes, never all zero (which the W3C format forbids). */
    private static String randomHex(int bytes) {
        byte[] value = new byte[bytes];
        do {
            RANDOM.nextBytes(value);
        } while (allZero(value));
        return HexFormat.of().formatHex(value);
    }

    private static boolean allZero(byte[] value) {
        for (byte b : value) {
            if (b != 0) {
                return false;
            }
        }
        return true;
    }
}
