package org.taskplan.server.core;

import java.util.List;
import java.util.Map;

/**
 * The exception hierarchy of the API, one class per error family. Each class fixes the {@link ErrorCode}; callers only
 * supply the detail and optional context.
 */
public final class ApiExceptions {

    private ApiExceptions() {}

    /** 404 {@code not_found}: no such resource, or it is not visible to the caller. */
    public static class NotFoundException extends ApiException {
        private static final long serialVersionUID = 1L;

        public NotFoundException(String detail, String resourceKey) {
            super(ErrorCode.NOT_FOUND, ErrorCode.NOT_FOUND.status(), detail, List.of(), resourceKey, Map.of());
        }
    }

    /** 409 {@code already_exists}: create on an existing type + plan + id. */
    public static class AlreadyExistsException extends ApiException {
        private static final long serialVersionUID = 1L;

        public AlreadyExistsException(String detail, String resourceKey) {
            super(
                    ErrorCode.ALREADY_EXISTS,
                    ErrorCode.ALREADY_EXISTS.status(),
                    detail,
                    List.of(),
                    resourceKey,
                    Map.of());
        }
    }

    /** 409 {@code version_conflict}: optimistic concurrency check failed (If-Match or replace version). */
    public static class VersionConflictException extends ApiException {
        private static final long serialVersionUID = 1L;

        public VersionConflictException(String detail, String resourceKey) {
            super(
                    ErrorCode.VERSION_CONFLICT,
                    ErrorCode.VERSION_CONFLICT.status(),
                    detail,
                    List.of(),
                    resourceKey,
                    Map.of());
        }
    }

    /**
     * 400 or 422 for a bad request: {@code invalid} (400), {@code schema_violation}, {@code cycle} or
     * {@code invalid_reference} (422). The status follows the code.
     */
    public static class InvalidException extends ApiException {
        private static final long serialVersionUID = 1L;

        public InvalidException(ErrorCode code, String detail, List<FieldError> errors) {
            super(requireInvalid(code), code.status(), detail, errors, null, Map.of());
        }

        public InvalidException(String detail) {
            this(ErrorCode.INVALID, detail, List.of());
        }

        private static ErrorCode requireInvalid(ErrorCode code) {
            return switch (code) {
                case INVALID, SCHEMA_VIOLATION, CYCLE, INVALID_REFERENCE -> code;
                default -> throw new IllegalArgumentException("not an invalid-request code: " + code);
            };
        }
    }

    /** 401 {@code unauthorized}: no or invalid credentials. */
    public static class UnauthorizedException extends ApiException {
        private static final long serialVersionUID = 1L;

        public UnauthorizedException(String detail) {
            super(ErrorCode.UNAUTHORIZED, detail);
        }
    }

    /** 403 {@code forbidden}: authenticated but not allowed. */
    public static class ForbiddenException extends ApiException {
        private static final long serialVersionUID = 1L;

        public ForbiddenException(String detail) {
            super(ErrorCode.FORBIDDEN, detail);
        }
    }

    /** 410 {@code compacted}: a watch asked for a revision older than the retention window. */
    public static class GoneException extends ApiException {
        private static final long serialVersionUID = 1L;

        public GoneException(String detail) {
            super(ErrorCode.COMPACTED, detail);
        }
    }

    /**
     * A write-time hook rejected the request. The status comes from the hook (typically 403 or 422); the problem
     * document carries the hook name in {@code hook}.
     */
    public static class AdmissionDeniedException extends ApiException {
        private static final long serialVersionUID = 1L;

        public AdmissionDeniedException(int status, String hook, String detail) {
            super(ErrorCode.ADMISSION_DENIED, status, detail, List.of(), null, Map.of("hook", hook));
        }
    }

    /** 429 {@code too_many_requests}. */
    public static class TooManyRequestsException extends ApiException {
        private static final long serialVersionUID = 1L;

        public TooManyRequestsException(String detail) {
            super(ErrorCode.TOO_MANY_REQUESTS, detail);
        }
    }
}
