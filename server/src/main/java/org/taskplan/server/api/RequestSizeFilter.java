package org.taskplan.server.api;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import jakarta.servlet.http.HttpServletResponse;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.web.filter.OncePerRequestFilter;
import org.taskplan.server.core.ErrorCode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Refuses any request body over {@value #MAX_REQUEST_BYTES} bytes with 413 {@code payload_too_large} (PRD.md, Limits). A
 * declared {@code Content-Length} is checked without reading; a body of unknown length is read up to the limit first and
 * then replayed to the application.
 */
public final class RequestSizeFilter extends OncePerRequestFilter {

    static final int MAX_REQUEST_BYTES = 2 << 20;

    private static final JsonMapper JSON = JsonMapper.builder().build();

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        long length = request.getContentLengthLong();
        if (length > MAX_REQUEST_BYTES) {
            reject(request, response);
            return;
        }
        if (length >= 0 || request.getHeader("Transfer-Encoding") == null) {
            chain.doFilter(request, response);
            return;
        }
        byte[] body = request.getInputStream().readNBytes(MAX_REQUEST_BYTES + 1);
        if (body.length > MAX_REQUEST_BYTES) {
            reject(request, response);
            return;
        }
        chain.doFilter(replaying(request, body), response);
    }

    private static HttpServletRequest replaying(HttpServletRequest request, byte[] body) {
        ByteArrayInputStream source = new ByteArrayInputStream(body);
        ServletInputStream stream = new ServletInputStream() {
            @Override
            public int read() {
                return source.read();
            }

            @Override
            public int read(byte[] buffer, int offset, int length) {
                return source.read(buffer, offset, length);
            }

            @Override
            public boolean isFinished() {
                return source.available() == 0;
            }

            @Override
            public boolean isReady() {
                return true;
            }

            @Override
            public void setReadListener(ReadListener listener) {
                throw new IllegalStateException("asynchronous reads are not supported");
            }
        };
        return new HttpServletRequestWrapper(request) {
            @Override
            public ServletInputStream getInputStream() {
                return stream;
            }
        };
    }

    private static void reject(HttpServletRequest request, HttpServletResponse response) throws IOException {
        ErrorCode code = ErrorCode.PAYLOAD_TOO_LARGE;
        Map<String, Object> problem = new LinkedHashMap<>();
        problem.put("type", "urn:taskplan:error:" + code.code());
        problem.put("title", code.title());
        problem.put("status", code.status());
        problem.put("detail", "request body exceeds " + MAX_REQUEST_BYTES + " bytes");
        problem.put("instance", request.getRequestURI());
        problem.put("code", code.code());
        response.setStatus(code.status());
        response.setContentType("application/problem+json");
        response.getOutputStream().write(JSON.writeValueAsBytes(problem));
    }
}
