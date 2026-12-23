package org.taskplan.server.api;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.core.Ordered;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Component;
import org.springframework.web.ErrorResponse;
import org.springframework.web.context.request.ServletWebRequest;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.HandlerExceptionResolver;
import org.springframework.web.servlet.ModelAndView;
import tools.jackson.databind.json.JsonMapper;

/**
 * Renders framework errors raised before a handler is selected (unknown path, unsupported method) as taskplan problem
 * documents. {@link ProblemAdvice} only sees exceptions raised once a {@link HandlerMethod} is chosen, so without this
 * resolver Spring's {@code DefaultHandlerExceptionResolver} would answer with a problem body lacking the taskplan
 * {@code code}, {@code type} and {@code instance} members.
 */
@Component
class ProblemHandlerExceptionResolver implements HandlerExceptionResolver, Ordered {

    private static final JsonMapper JSON = JsonMapper.shared();

    private final ProblemAdvice advice;

    ProblemHandlerExceptionResolver(ProblemAdvice advice) {
        this.advice = advice;
    }

    @Override
    public int getOrder() {
        return Ordered.HIGHEST_PRECEDENCE;
    }

    @Override
    public ModelAndView resolveException(
            HttpServletRequest request, HttpServletResponse response, Object handler, Exception ex) {
        if (handler instanceof HandlerMethod || !(ex instanceof ErrorResponse)) {
            return null;
        }
        ResponseEntity<Object> entity = advice.handleUnexpected(ex, new ServletWebRequest(request, response));
        if (!(entity.getBody() instanceof ProblemDetail problem)) {
            return null;
        }
        try {
            write(problem, entity.getStatusCode(), entity.getHeaders(), response);
        } catch (IOException e) {
            throw new IllegalStateException("Cannot write problem document", e);
        }
        return new ModelAndView();
    }

    private static void write(
            ProblemDetail problem,
            HttpStatusCode status,
            org.springframework.http.HttpHeaders headers,
            HttpServletResponse response)
            throws IOException {
        Map<String, Object> doc = new LinkedHashMap<>();
        if (problem.getType() != null) {
            doc.put("type", problem.getType().toString());
        }
        if (problem.getTitle() != null) {
            doc.put("title", problem.getTitle());
        }
        doc.put("status", status.value());
        if (problem.getDetail() != null) {
            doc.put("detail", problem.getDetail());
        }
        if (problem.getInstance() != null) {
            doc.put("instance", problem.getInstance().toString());
        }
        if (problem.getProperties() != null) {
            doc.putAll(problem.getProperties());
        }
        headers.forEach((name, values) -> values.forEach(value -> response.addHeader(name, value)));
        response.setStatus(status.value());
        response.setContentType(MediaType.APPLICATION_PROBLEM_JSON_VALUE);
        response.getOutputStream().write(JSON.writeValueAsBytes(doc));
    }
}
