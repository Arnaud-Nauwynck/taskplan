package org.taskplan.cli.client;

import java.util.LinkedHashMap;
import java.util.Map;
import org.taskplan.client.Json;

/**
 * The outcome of one API call: the HTTP status and the response body exactly as received.
 *
 * @param status the HTTP status code, or {@link #NO_RESPONSE} when no HTTP response arrived (connection refused, timeout)
 * @param body the response body; for {@link #NO_RESPONSE} a synthesized problem document
 */
public record ApiResult(int status, String body) {

    /** Status used when the request failed before any HTTP response was received. */
    public static final int NO_RESPONSE = 0;

    /** A result for a call that never reached the server: a problem document with code {@code unavailable}. */
    static ApiResult unavailable(String detail) {
        return localProblem(NO_RESPONSE, 503, "unavailable", "Server unavailable", detail);
    }

    /**
     * A problem document the client itself produced, without a server call. {@code status} is the HTTP-style status it
     * maps to, so {@link ExitCodes#of} gives the matching exit code.
     */
    public static ApiResult localProblem(
            int transportStatus, int problemStatus, String code, String title, String detail) {
        Map<String, Object> problem = new LinkedHashMap<>();
        problem.put("type", "about:blank");
        problem.put("title", title);
        problem.put("status", problemStatus);
        problem.put("code", code);
        problem.put("detail", detail);
        return new ApiResult(transportStatus, Json.write(problem, false));
    }
}
