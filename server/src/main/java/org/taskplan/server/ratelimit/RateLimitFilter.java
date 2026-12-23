package org.taskplan.server.ratelimit;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.time.Clock;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import org.springframework.http.HttpHeaders;
import org.springframework.web.filter.OncePerRequestFilter;
import org.taskplan.server.TaskplanProperties;
import org.taskplan.server.TaskplanProperties.RateLimit.PrincipalClass;
import org.taskplan.server.core.ErrorCode;
import org.taskplan.server.security.Principal;
import org.taskplan.server.security.Principals;
import tools.jackson.databind.json.JsonMapper;

/**
 * Applies the per-principal token buckets to the API and MCP paths (PRD.md, API rate limits). It runs after the bearer token
 * filter, so the principal is known; an unauthenticated request is passed on to the authorization step, which answers 401.
 * A request over its bucket gets 429 {@code too_many_requests} with a {@code Retry-After} header, and the chain stops there.
 *
 * <p>Reads are GET, HEAD and OPTIONS; every other method is a write. MCP calls are POSTs, so they count as writes.
 */
public final class RateLimitFilter extends OncePerRequestFilter {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final TaskplanProperties.RateLimit settings;
    private final RateLimiter limiter;

    public RateLimitFilter(TaskplanProperties.RateLimit settings, Clock clock) {
        this.settings = settings;
        this.limiter = new RateLimiter(clock);
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        if (!settings.enabled()) {
            return true;
        }
        String path = request.getRequestURI();
        return !(path.startsWith("/api/") || path.equals("/api") || path.startsWith("/mcp"));
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        Optional<Principal> current = Principals.current();
        if (current.isEmpty()) {
            chain.doFilter(request, response);
            return;
        }
        Principal principal = current.get();
        TaskplanProperties.RateLimit.Limits limits = settings.limitsFor(classOf(principal));
        boolean read = isRead(request.getMethod());
        RateLimiter.Decision decision = read
                ? limiter.tryAcquire(principal.id() + " read", limits.readsPerSecond(), limits.readsBurst())
                : limiter.tryAcquire(principal.id() + " write", limits.writesPerSecond(), limits.writesBurst());
        if (decision.allowed()) {
            chain.doFilter(request, response);
            return;
        }
        reject(response, request.getRequestURI(), decision.retryAfter());
    }

    /** The class of {@code principal}: its configured class, else by kind (a user is human, anything else an agent). */
    PrincipalClass classOf(Principal principal) {
        PrincipalClass configured = settings.principals().get(principal.id());
        if (configured != null) {
            return configured;
        }
        return switch (principal.kind()) {
            case USER -> PrincipalClass.HUMAN;
            case SYSTEM -> PrincipalClass.OPERATOR;
            case SERVICE_ACCOUNT, GROUP -> PrincipalClass.AGENT;
        };
    }

    static boolean isRead(String method) {
        String m = method.toUpperCase(Locale.ROOT);
        return m.equals("GET") || m.equals("HEAD") || m.equals("OPTIONS");
    }

    /** Writes the 429 problem document, with {@code Retry-After} in whole seconds. */
    static void reject(HttpServletResponse response, String path, Duration retryAfter) throws IOException {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("type", "urn:taskplan:error:" + ErrorCode.TOO_MANY_REQUESTS.code());
        body.put("title", ErrorCode.TOO_MANY_REQUESTS.title());
        body.put("status", 429);
        body.put("detail", "rate limit exceeded for this principal; retry after the Retry-After delay");
        body.put("instance", path);
        body.put("code", ErrorCode.TOO_MANY_REQUESTS.code());
        response.setStatus(429);
        response.setContentType("application/problem+json");
        response.setHeader(HttpHeaders.RETRY_AFTER, String.valueOf(retryAfter.toSeconds()));
        response.getOutputStream().write(JSON.writeValueAsBytes(body));
    }
}
