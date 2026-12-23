package org.taskplan.server.metrics;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.time.Duration;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import org.taskplan.server.core.TypeCatalog;

/**
 * Records the API meters of every request under {@code /api/} (PRD-technical.md, Observability): the latency per verb and type,
 * the status, watch requests, and claim conflicts (a lease create answered 409). It runs before the security filters, so it
 * also sees refused requests. A resource path names its type only when the type is registered; any other name counts as
 * {@code unknown}, so a client cannot create new metric series by inventing type names.
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 1)
public final class ApiMetricsFilter extends OncePerRequestFilter {

    private static final Pattern RESOURCE_PATH = Pattern.compile("^/api/v1/plans/([^/]+)/([^/]+)(?:/([^/]+))?/?$");
    private static final Pattern EVERY_PLAN_PATH = Pattern.compile("^/api/v1/resources/([^/]+)/?$");
    private static final String WATCH_PATH = "/api/v1/watch";

    private final TaskplanMetrics metrics;
    private final TypeCatalog types;

    public ApiMetricsFilter(TaskplanMetrics metrics, TypeCatalog types) {
        this.metrics = metrics;
        this.types = types;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String path = request.getRequestURI();
        if (!path.startsWith("/api/")) {
            chain.doFilter(request, response);
            return;
        }
        long started = System.nanoTime();
        try {
            chain.doFilter(request, response);
        } finally {
            record(request, path, response.getStatus(), Duration.ofNanos(System.nanoTime() - started));
        }
    }

    private void record(HttpServletRequest request, String path, int status, Duration latency) {
        if (WATCH_PATH.equals(path) || "true".equals(request.getParameter("watch"))) {
            metrics.watchRequest(status);
            return;
        }
        Matcher everyPlan = EVERY_PLAN_PATH.matcher(path);
        if (everyPlan.matches()) {
            String type = types.contains(everyPlan.group(1)) ? everyPlan.group(1) : "unknown";
            metrics.apiRequest(verb(request.getMethod(), false), type, status, latency);
            return;
        }
        Matcher matcher = RESOURCE_PATH.matcher(path);
        if (!matcher.matches()) {
            metrics.apiRequest(request.getMethod().toLowerCase(Locale.ROOT), "none", status, latency);
            return;
        }
        String type = types.contains(matcher.group(2)) ? matcher.group(2) : "unknown";
        String verb = verb(request.getMethod(), matcher.group(3) != null);
        metrics.apiRequest(verb, type, status, latency);
        if ("create".equals(verb) && "lease".equals(type) && status == 409) {
            metrics.claimConflict();
        }
    }

    /** The verb of a resource request: a read with an id is a get, without one a list. */
    static String verb(String method, boolean hasId) {
        return switch (method) {
            case "GET" -> hasId ? "get" : "list";
            case "POST" -> "create";
            case "PUT" -> "replace";
            case "PATCH" -> "patch";
            case "DELETE" -> "delete";
            default -> method.toLowerCase(Locale.ROOT);
        };
    }
}
