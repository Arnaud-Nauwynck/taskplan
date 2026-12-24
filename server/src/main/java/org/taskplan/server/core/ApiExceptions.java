package org.taskplan.server.core;

import java.time.Duration;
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

    /** 404 {@code unknown_type}: the type is not registered (no built-in type of that name, and no registry entry). */
    public static class UnknownTypeException extends ApiException {
        private static final long serialVersionUID = 1L;

        public UnknownTypeException(String type) {
            super(ErrorCode.UNKNOWN_TYPE, "unknown resource type '" + type + "'");
        }
    }

    /** 409 {@code inherited_object}: a write through a descendant plan to an object owned by an ancestor (PRD.md, Plan). */
    public static class InheritedObjectException extends ApiException {
        private static final long serialVersionUID = 1L;

        public InheritedObjectException(String resourceKey, String owningPlan) {
            super(
                    ErrorCode.INHERITED_OBJECT,
                    ErrorCode.INHERITED_OBJECT.status(),
                    "object " + resourceKey + " is owned by plan '" + owningPlan + "'; write it through that plan",
                    List.of(),
                    resourceKey,
                    Map.of("owningPlan", owningPlan));
        }
    }

    /** 409 {@code plan_terminating}: a create in a plan or sub-plan whose cascading delete has started (PRD.md, Plan). */
    public static class PlanTerminatingException extends ApiException {
        private static final long serialVersionUID = 1L;

        public PlanTerminatingException(String plan, String target) {
            super(
                    ErrorCode.PLAN_TERMINATING,
                    ErrorCode.PLAN_TERMINATING.status(),
                    "plan '" + plan + "' is being deleted; nothing can be created in it or its sub-plans",
                    List.of(),
                    target,
                    Map.of("terminatingPlan", plan));
        }
    }

    /** 409 {@code plan_not_empty}: deleting a plan that still has sub-plans or resources (PRD.md, Plan). */
    public static class PlanNotEmptyException extends ApiException {
        private static final long serialVersionUID = 1L;

        public PlanNotEmptyException(String plan) {
            super(
                    ErrorCode.PLAN_NOT_EMPTY,
                    ErrorCode.PLAN_NOT_EMPTY.status(),
                    "plan '" + plan + "' still has sub-plans or resources; delete them first",
                    List.of(),
                    null,
                    Map.of());
        }
    }

    /** 409 with one of the type-registry codes: {@code type_in_use} or {@code builtin_type}. */
    public static class TypeConflictException extends ApiException {
        private static final long serialVersionUID = 1L;

        public TypeConflictException(ErrorCode code, String detail, String resourceKey) {
            super(requireTypeConflict(code), code.status(), detail, List.of(), resourceKey, Map.of());
        }

        private static ErrorCode requireTypeConflict(ErrorCode code) {
            return switch (code) {
                case TYPE_IN_USE, BUILTIN_TYPE -> code;
                default -> throw new IllegalArgumentException("not a type conflict code: " + code);
            };
        }
    }

    /**
     * 409 {@code busy}: deleting a workspace that holds an unexpired lease or has an unfinished taskrun (PRD.md, Garbage
     * collection, Busy workspace).
     */
    public static class BusyException extends ApiException {
        private static final long serialVersionUID = 1L;

        public BusyException(String detail, String resourceKey) {
            super(ErrorCode.BUSY, ErrorCode.BUSY.status(), detail, List.of(), resourceKey, Map.of());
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
                case INVALID,
                        FIELD_NOT_INDEXED,
                        INVALID_TYPE,
                        SCHEMA_VIOLATION,
                        CYCLE,
                        INVALID_REFERENCE,
                        DANGLING_OWNER,
                        OWNER_CYCLE,
                        DELETION_IN_PROGRESS -> code;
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
    public static class PayloadTooLargeException extends ApiException {
        private static final long serialVersionUID = 1L;

        public PayloadTooLargeException(String detail) {
            super(ErrorCode.PAYLOAD_TOO_LARGE, detail);
        }
    }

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
            this(ErrorCode.ADMISSION_DENIED, status, hook, detail);
        }

        /** A rejection with the error code of the rule that made it, e.g. {@code invalid_reference}. */
        public AdmissionDeniedException(ErrorCode code, int status, String hook, String detail) {
            super(code, status, detail, List.of(), null, Map.of("hook", hook));
        }

        /** As above; a non-null {@code owningPlan} is added to the problem, so clients can retry there. */
        public AdmissionDeniedException(ErrorCode code, int status, String hook, String detail, String owningPlan) {
            super(
                    code,
                    status,
                    detail,
                    List.of(),
                    null,
                    owningPlan == null ? Map.of("hook", hook) : Map.of("hook", hook, "owningPlan", owningPlan));
        }
    }

    /** 422 {@code idempotency_mismatch}: an {@code Idempotency-Key} was reused with a different request. */
    public static class IdempotencyMismatchException extends ApiException {
        private static final long serialVersionUID = 1L;

        public IdempotencyMismatchException(String key) {
            super(
                    ErrorCode.IDEMPOTENCY_MISMATCH,
                    ErrorCode.IDEMPOTENCY_MISMATCH.status(),
                    "Idempotency-Key '" + key + "' was already used with a different request",
                    List.of(),
                    null,
                    Map.of());
        }
    }

    /** 429 {@code too_many_requests}. */
    public static class TooManyRequestsException extends ApiException {
        private static final long serialVersionUID = 1L;

        private final Duration retryAfter;

        public TooManyRequestsException(String detail) {
            this(detail, null);
        }

        /** @param retryAfter when the caller may retry, sent as {@code Retry-After}; null when unknown */
        public TooManyRequestsException(String detail, Duration retryAfter) {
            super(ErrorCode.TOO_MANY_REQUESTS, detail);
            this.retryAfter = retryAfter;
        }

        /** The delay sent as {@code Retry-After}, or null when none was given. */
        public Duration retryAfter() {
            return retryAfter;
        }
    }
}
