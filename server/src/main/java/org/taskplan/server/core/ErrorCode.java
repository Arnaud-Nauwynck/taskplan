package org.taskplan.server.core;

/**
 * Stable error codes of the API (PRD-technical.md, Errors). Each code carries its default HTTP status and title. The
 * {@code code} string is part of the API contract: clients may switch on it, and it never changes once published.
 *
 * <p>CLI exit codes are derived from the HTTP status (PRD.md, Exit codes): 409 to 3, 404 to 4, 400/422 to 5, 401/403
 * to 6, 5xx to 7.
 */
public enum ErrorCode {
    NOT_FOUND("not_found", 404, "Not Found"),
    UNKNOWN_TYPE("unknown_type", 404, "Not Found"),
    INHERITED_OBJECT("inherited_object", 409, "Conflict"),
    PLAN_NOT_EMPTY("plan_not_empty", 409, "Conflict"),
    PLAN_TERMINATING("plan_terminating", 409, "Conflict"),
    BUSY("busy", 409, "Conflict"),
    ALREADY_EXISTS("already_exists", 409, "Conflict"),
    TYPE_IN_USE("type_in_use", 409, "Conflict"),
    BUILTIN_TYPE("builtin_type", 409, "Conflict"),
    VERSION_CONFLICT("version_conflict", 409, "Conflict"),
    CLAIMED_BY_OTHER("claimed_by_other", 409, "Conflict"),
    NOT_READY("not_ready", 409, "Conflict"),
    INVALID("invalid", 400, "Bad Request"),
    PAYLOAD_TOO_LARGE("payload_too_large", 413, "Payload Too Large"),
    FIELD_NOT_INDEXED("field_not_indexed", 400, "Bad Request"),
    INVALID_TYPE("invalid_type", 422, "Unprocessable Content"),
    SCHEMA_VIOLATION("schema_violation", 422, "Unprocessable Content"),
    CYCLE("cycle", 422, "Unprocessable Content"),
    IDEMPOTENCY_MISMATCH("idempotency_mismatch", 422, "Unprocessable Content"),
    INVALID_REFERENCE("invalid_reference", 422, "Unprocessable Content"),
    DANGLING_OWNER("dangling_owner", 422, "Unprocessable Content"),
    OWNER_CYCLE("owner_cycle", 422, "Unprocessable Content"),
    DELETION_IN_PROGRESS("deletion_in_progress", 422, "Unprocessable Content"),
    UNAUTHORIZED("unauthorized", 401, "Unauthorized"),
    FORBIDDEN("forbidden", 403, "Forbidden"),
    COMPACTED("compacted", 410, "Gone"),
    ADMISSION_DENIED("admission_denied", 403, "Forbidden"),
    TOO_MANY_REQUESTS("too_many_requests", 429, "Too Many Requests"),
    INTERNAL("internal", 500, "Internal Server Error");

    private final String code;
    private final int status;
    private final String title;

    ErrorCode(String code, int status, String title) {
        this.code = code;
        this.status = status;
        this.title = title;
    }

    /** The stable wire value, e.g. {@code version_conflict}. */
    public String code() {
        return code;
    }

    /** The default HTTP status. {@link #ADMISSION_DENIED} takes its status from the hook instead. */
    public int status() {
        return status;
    }

    /** Short human title used in the problem document. */
    public String title() {
        return title;
    }

    /** The code for a bare HTTP status (framework errors without a taskplan code). */
    public static ErrorCode forStatus(int status) {
        return switch (status) {
            case 401 -> UNAUTHORIZED;
            case 403 -> FORBIDDEN;
            case 404 -> NOT_FOUND;
            case 409 -> VERSION_CONFLICT;
            case 410 -> COMPACTED;
            case 429 -> TOO_MANY_REQUESTS;
            default -> status >= 500 ? INTERNAL : INVALID;
        };
    }
}
