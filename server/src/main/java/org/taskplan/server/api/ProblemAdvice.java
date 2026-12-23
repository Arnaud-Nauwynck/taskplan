package org.taskplan.server.api;

import java.net.URI;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.web.ErrorResponse;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.context.request.ServletWebRequest;
import org.springframework.web.context.request.WebRequest;
import org.springframework.web.servlet.mvc.method.annotation.ResponseEntityExceptionHandler;
import org.taskplan.server.core.ApiException;
import org.taskplan.server.core.ApiExceptions.TooManyRequestsException;
import org.taskplan.server.core.ErrorCode;

/**
 * Renders every error as an RFC 9457 problem document ({@code application/problem+json}) carrying the stable taskplan
 * {@code code} (PRD-technical.md, Errors). Members: {@code type}, {@code title}, {@code status}, {@code detail},
 * {@code instance} (request path), {@code code}, and optional {@code errors} (JSON pointer + message),
 * {@code resourceKey} and error-specific members such as {@code hook}.
 *
 * <p>Framework errors (malformed JSON, unsupported method, ...) go through the inherited handlers and get the code
 * derived from their status. Unexpected exceptions become {@code 500 internal}; their message is logged, never sent.
 */
@RestControllerAdvice
public class ProblemAdvice extends ResponseEntityExceptionHandler {

    private static final Logger LOG = LoggerFactory.getLogger(ProblemAdvice.class);

    /** Namespace of the {@code type} URI of every problem document. */
    static final String TYPE_PREFIX = "urn:taskplan:error:";

    @ExceptionHandler(ApiException.class)
    protected ResponseEntity<Object> handleApi(ApiException ex, WebRequest request) {
        ProblemDetail body = ProblemDetail.forStatusAndDetail(HttpStatusCode.valueOf(ex.status()), ex.getMessage());
        HttpHeaders headers = new HttpHeaders();
        if (ex instanceof TooManyRequestsException throttled && throttled.retryAfter() != null) {
            headers.set(
                    HttpHeaders.RETRY_AFTER,
                    String.valueOf(throttled.retryAfter().toSeconds()));
        }
        body.setTitle(ex.code().title());
        body.setProperty("code", ex.code().code());
        if (!ex.errors().isEmpty()) {
            List<Map<String, String>> errors = ex.errors().stream()
                    .map(e -> Map.of("pointer", e.pointer(), "message", e.message()))
                    .toList();
            body.setProperty("errors", errors);
        }
        if (ex.resourceKey() != null) {
            body.setProperty("resourceKey", ex.resourceKey());
        }
        ex.properties().forEach(body::setProperty);
        return handleExceptionInternal(ex, body, headers, HttpStatusCode.valueOf(ex.status()), request);
    }

    @ExceptionHandler(Exception.class)
    protected ResponseEntity<Object> handleUnexpected(Exception ex, WebRequest request) {
        if (ex instanceof ErrorResponse response) {
            return handleExceptionInternal(
                    ex, response.getBody(), response.getHeaders(), response.getStatusCode(), request);
        }
        LOG.error("Unhandled error while serving {}", request.getDescription(false), ex);
        ProblemDetail body =
                ProblemDetail.forStatusAndDetail(HttpStatus.INTERNAL_SERVER_ERROR, "Internal server error");
        body.setTitle(ErrorCode.INTERNAL.title());
        body.setProperty("code", ErrorCode.INTERNAL.code());
        return handleExceptionInternal(ex, body, new HttpHeaders(), HttpStatus.INTERNAL_SERVER_ERROR, request);
    }

    /**
     * Adds the taskplan members to every problem document, including those the framework builds: {@code type},
     * {@code code} and {@code instance}.
     */
    @Override
    protected ResponseEntity<Object> handleExceptionInternal(
            Exception ex, Object body, HttpHeaders headers, HttpStatusCode statusCode, WebRequest request) {
        if (body instanceof ProblemDetail problem) {
            decorate(problem, ex, statusCode, request);
        }
        return super.handleExceptionInternal(ex, body, headers, statusCode, request);
    }

    private static void decorate(ProblemDetail problem, Exception ex, HttpStatusCode statusCode, WebRequest request) {
        if (problem.getProperties() == null || !problem.getProperties().containsKey("code")) {
            problem.setProperty("code", ErrorCode.forStatus(statusCode.value()).code());
        }
        String code = String.valueOf(problem.getProperties().get("code"));
        problem.setType(URI.create(TYPE_PREFIX + code));
        if (problem.getTitle() == null) {
            problem.setTitle(ErrorCode.forStatus(statusCode.value()).title());
        }
        problem.setInstance(requestUri(request));
    }

    private static URI requestUri(WebRequest request) {
        if (request instanceof ServletWebRequest servlet) {
            return URI.create(servlet.getRequest().getRequestURI());
        }
        return URI.create("/");
    }
}
