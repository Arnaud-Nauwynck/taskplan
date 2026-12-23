package org.taskplan.server.core;

import java.util.List;
import java.util.Map;

/**
 * Base of every error the API reports on purpose. The {@code ProblemAdvice} turns it into an RFC 9457 problem document
 * with the stable {@link ErrorCode}.
 */
public class ApiException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    /**
     * One problem within a request body or resource.
     *
     * @param pointer JSON pointer to the offending value, e.g. {@code /title}
     * @param message what is wrong with it
     */
    public record FieldError(String pointer, String message) {}

    private final ErrorCode code;
    private final int status;
    private final List<FieldError> errors;
    private final String resourceKey;
    private final Map<String, Object> properties;

    protected ApiException(
            ErrorCode code,
            int status,
            String detail,
            List<FieldError> errors,
            String resourceKey,
            Map<String, Object> properties) {
        super(detail);
        this.code = code;
        this.status = status;
        this.errors = List.copyOf(errors);
        this.resourceKey = resourceKey;
        this.properties = Map.copyOf(properties);
    }

    protected ApiException(ErrorCode code, String detail) {
        this(code, code.status(), detail, List.of(), null, Map.of());
    }

    public ErrorCode code() {
        return code;
    }

    public int status() {
        return status;
    }

    /** Field-level problems; empty when the error is not about specific fields. */
    public List<FieldError> errors() {
        return errors;
    }

    /** Key {@code type/plan/id} of the resource concerned, or null. */
    public String resourceKey() {
        return resourceKey;
    }

    /** Extra members of the problem document, e.g. {@code hook} for an admission denial. */
    public Map<String, Object> properties() {
        return properties;
    }
}
