package org.taskplan.server.logging;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Request context and access log (PRD-technical.md, logs): one JSON line per API call, with the fields of the MDC.
 *
 * <p>The filter runs first, so every log line written while serving a request carries {@code requestId} (the incoming {@code
 * X-Request-Id} when it is sane, otherwise a new UUID, echoed in the response) and {@code traceId} (from a W3C {@code
 * traceparent} header, when present). Once the chain returns, it logs the access line with {@code method}, {@code path} (no
 * query string), {@code status}, {@code latencyMs}, the resource coordinates {@code plan}, {@code type}, {@code id} (from the
 * path), {@code revision} (from the quoted {@code ETag} of the response) and {@code principal} (set by the authentication
 * filter through {@link #putPrincipal}).
 *
 * <p>Headers are never logged: the {@code Authorization} header and the request body, which can carry secrets, stay out of the
 * logs.
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
public final class RequestLogFilter extends OncePerRequestFilter {

    /** Name of the access log, so that it can be routed or silenced on its own. */
    public static final String ACCESS_LOGGER = "taskplan.access";

    /** MDC keys, the same names as the runner log (see PRD-technical.md). */
    public static final String REQUEST_ID = "requestId";

    public static final String TRACE_ID = "traceId";
    public static final String PRINCIPAL = "principal";
    public static final String TYPE = "type";
    public static final String PLAN = "plan";
    public static final String ID = "id";
    public static final String REVISION = "revision";

    static final String REQUEST_ID_HEADER = "X-Request-Id";

    private static final Logger ACCESS = LoggerFactory.getLogger(ACCESS_LOGGER);

    private static final Pattern SAFE_REQUEST_ID = Pattern.compile("[A-Za-z0-9._-]{1,128}");
    private static final Pattern TRACEPARENT = Pattern.compile("[0-9a-f]{2}-([0-9a-f]{32})-[0-9a-f]{16}-[0-9a-f]{2}");
    private static final Pattern RESOURCE_PATH = Pattern.compile("^/api/v1/plans/([^/]+)/([^/]+)(?:/([^/]+))?/?$");

    /**
     * Records the principal of the request, as the id of the principal ({@code user:admin}). Called by the authentication
     * filter once a credential resolves; never with a secret.
     */
    public static void putPrincipal(String principalId) {
        MDC.put(PRINCIPAL, principalId);
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        long started = System.nanoTime();
        try {
            String requestId = requestId(request);
            MDC.put(REQUEST_ID, requestId);
            response.setHeader(REQUEST_ID_HEADER, requestId);
            String traceId = traceId(request.getHeader("traceparent"));
            if (traceId != null) {
                MDC.put(TRACE_ID, traceId);
            }
            MDC.put("method", request.getMethod());
            String path = request.getRequestURI();
            MDC.put("path", path);
            putResourceCoordinates(path);
            chain.doFilter(request, response);
        } finally {
            long latencyMs = (System.nanoTime() - started) / 1_000_000;
            MDC.put("status", String.valueOf(response.getStatus()));
            MDC.put("latencyMs", String.valueOf(latencyMs));
            String revision = revision(response.getHeader("ETag"));
            if (revision != null) {
                MDC.put(REVISION, revision);
            }
            ACCESS.info("request completed");
            MDC.clear();
        }
    }

    private void putResourceCoordinates(String path) {
        Matcher matcher = RESOURCE_PATH.matcher(path);
        if (!matcher.matches()) {
            return;
        }
        MDC.put(PLAN, matcher.group(1));
        MDC.put(TYPE, matcher.group(2));
        if (matcher.group(3) != null) {
            MDC.put(ID, matcher.group(3));
        }
    }

    /** The incoming request id when it is short and plain, otherwise a new one: it ends up in the logs and a header. */
    static String requestId(HttpServletRequest request) {
        String incoming = request.getHeader(REQUEST_ID_HEADER);
        if (incoming != null && SAFE_REQUEST_ID.matcher(incoming).matches()) {
            return incoming;
        }
        return UUID.randomUUID().toString();
    }

    /** The trace id of a W3C {@code traceparent} header, or null when the header is missing or malformed. */
    static String traceId(String traceparent) {
        if (traceparent == null) {
            return null;
        }
        Matcher matcher = TRACEPARENT.matcher(traceparent.strip());
        return matcher.matches() ? matcher.group(1) : null;
    }

    /** The version of an ETag such as {@code "7"}, without the quotes; null when absent. */
    static String revision(String etag) {
        if (etag == null || etag.length() < 2 || !etag.startsWith("\"") || !etag.endsWith("\"")) {
            return null;
        }
        return etag.substring(1, etag.length() - 1);
    }
}
