package org.taskplan.server.api;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.UUID;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import org.taskplan.server.core.AuditRecord;
import org.taskplan.server.core.WriteContext;
import org.taskplan.server.security.Principal;
import org.taskplan.server.security.Principals;

/**
 * Binds a {@link WriteContext} for every request, so the audit log records the request's correlation id and principal with
 * each write the request makes. The id is the {@code X-Request-Id} header when the client sends one, else a fresh UUID. The
 * actor is the authenticated principal; the store falls back to the resource's last writer when there is none. This filter
 * runs after the security chain, which authenticates the request.
 */
@Component
public class WriteContextFilter extends OncePerRequestFilter {

    /** Request header carrying the correlation id. */
    static final String REQUEST_ID = "X-Request-Id";

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String header = request.getHeader(REQUEST_ID);
        String requestId =
                header == null || header.isBlank() ? UUID.randomUUID().toString() : header;
        String actor = Principals.current().map(Principal::id).orElse(null);
        WriteContext context = new WriteContext(actor, verbOf(request.getMethod()), requestId);
        Failure failure = new Failure();
        ScopedValue.where(WriteContext.CURRENT, context).run(() -> {
            try {
                chain.doFilter(request, response);
            } catch (ServletException | IOException | RuntimeException e) {
                failure.cause = e;
            }
        });
        if (failure.cause instanceof ServletException e) {
            throw e;
        }
        if (failure.cause instanceof IOException e) {
            throw e;
        }
        if (failure.cause instanceof RuntimeException e) {
            throw e;
        }
    }

    /** The audit verb of a request method; null for methods that do not write (the store derives the verb then). */
    static String verbOf(String method) {
        return switch (method) {
            case "POST" -> AuditRecord.CREATE;
            case "PUT" -> AuditRecord.REPLACE;
            case "PATCH" -> AuditRecord.PATCH;
            case "DELETE" -> AuditRecord.DELETE;
            default -> null;
        };
    }

    /** Carries a checked failure out of the scoped run. */
    private static final class Failure {
        Exception cause;
    }
}
