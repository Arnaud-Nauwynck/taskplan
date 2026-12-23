package org.taskplan.server.api;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Pattern;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import org.taskplan.server.core.AuditRecord;
import org.taskplan.server.core.ErrorCode;
import org.taskplan.server.core.WriteContext;
import org.taskplan.server.security.Authorizer;
import org.taskplan.server.security.Principal;
import org.taskplan.server.security.Principals;
import org.taskplan.server.security.Verb;
import tools.jackson.databind.json.JsonMapper;

/**
 * Binds a {@link WriteContext} for every request, so the audit log records the request's correlation id and principal with
 * each write the request makes. The id is the {@code X-Request-Id} header when the client sends one, else a fresh UUID. The
 * actor is the authenticated principal; the store falls back to the resource's last writer when there is none. This filter
 * runs after the security chain, which authenticates the request.
 *
 * <p>On a write, the {@code Taskplan-As} header (PRD.md, Security, impersonation) attributes the write to another actor,
 * and the audit record keeps both. It changes attribution only: authorization and admission still judge the authenticated
 * principal. A principal with {@code impersonate} on every type may name any user, service account or agent; one with it on
 * {@code comment} only (a runner) may only create comments, as {@code agent:<name>}, where {@link ResourceController}
 * checks that the name is the agent of one of its taskruns on the commented task.
 */
@Component
public class WriteContextFilter extends OncePerRequestFilter {

    /** Request header carrying the correlation id. */
    static final String REQUEST_ID = "X-Request-Id";

    /** Request header naming the actor a write is made as. */
    static final String IMPERSONATE = "Taskplan-As";

    static final String AGENT_PREFIX = "agent:";

    private static final String COMMENT = "comment";
    private static final Pattern ACTOR = Pattern.compile("(user|service-account|agent):[^\\s]{1,250}");
    private static final Pattern COMMENT_COLLECTION = Pattern.compile("/api/v1/plans/[^/]+/comment/?");
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final Authorizer authorizer;

    public WriteContextFilter(Authorizer authorizer) {
        this.authorizer = authorizer;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String header = request.getHeader(REQUEST_ID);
        String requestId =
                header == null || header.isBlank() ? UUID.randomUUID().toString() : header;
        String verb = verbOf(request.getMethod());
        Optional<Principal> principal = Principals.current();
        String actor = principal.map(Principal::id).orElse(null);
        String impersonatedBy = null;
        String as = request.getHeader(IMPERSONATE);
        if (as != null && verb != null && principal.isPresent()) {
            String target = as.strip();
            if (!authorizer.allowsAllTypes(principal.get(), Verb.IMPERSONATE)) {
                if (!authorizer.allows(principal.get(), COMMENT, Verb.IMPERSONATE)
                        || !"POST".equals(request.getMethod())
                        || !COMMENT_COLLECTION.matcher(request.getRequestURI()).matches()) {
                    reject(request, response, ErrorCode.FORBIDDEN, "forbidden: " + actor + " may not impersonate here");
                    return;
                }
                // never a user or service account: the name is the agent of a taskrun, which the runner writes itself
                target = AGENT_PREFIX + (target.startsWith(AGENT_PREFIX) ? target.substring(6) : target);
            }
            if (!ACTOR.matcher(target).matches()) {
                reject(
                        request,
                        response,
                        ErrorCode.INVALID,
                        IMPERSONATE + " must be user:<name>, service-account:<name> or agent:<name>");
                return;
            }
            impersonatedBy = actor;
            actor = target;
        }
        WriteContext context = new WriteContext(actor, verb, requestId, impersonatedBy);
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

    private static void reject(HttpServletRequest request, HttpServletResponse response, ErrorCode code, String detail)
            throws IOException {
        Map<String, Object> problem = new LinkedHashMap<>();
        problem.put("type", "urn:taskplan:error:" + code.code());
        problem.put("title", code.title());
        problem.put("status", code.status());
        problem.put("detail", detail);
        problem.put("instance", request.getRequestURI());
        problem.put("code", code.code());
        response.setStatus(code.status());
        response.setContentType("application/problem+json");
        response.getOutputStream().write(JSON.writeValueAsBytes(problem));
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
