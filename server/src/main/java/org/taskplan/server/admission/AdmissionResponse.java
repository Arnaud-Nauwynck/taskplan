package org.taskplan.server.admission;

import org.taskplan.server.core.ErrorCode;
import tools.jackson.databind.node.ArrayNode;

/**
 * A hook's decision (PRD.md, Admission hooks).
 *
 * @param allowed whether the write may go on
 * @param code HTTP status of a rejection (403 for policy, 422 for validation); 200 when allowed
 * @param message why, for the rejection body
 * @param patch RFC 6902 JSON Patch applied to the object by a mutating hook, or null for none; ignored on rejection and
 *     on a delete (there is no object to patch)
 * @param error the stable error code of a rejection, or null for {@link ErrorCode#ADMISSION_DENIED}; a rule with its own
 *     code (such as {@link ErrorCode#INVALID_REFERENCE}) sets it so clients can switch on it
 * @param owningPlan for an {@link ErrorCode#INHERITED_OBJECT} rejection, the plan the write belongs in (the
 *     {@code owningPlan} member of the problem); else null
 */
public record AdmissionResponse(
        boolean allowed, int code, String message, ArrayNode patch, ErrorCode error, String owningPlan) {

    /** Status of a rejection that does not give one. */
    public static final int DEFAULT_DENY_CODE = 403;

    public AdmissionResponse {
        if (allowed) {
            code = 200;
        } else if (code < 400 || code > 599) {
            throw new IllegalArgumentException("a rejection needs an error status, got " + code);
        }
        if (message == null) {
            message = allowed ? "" : "rejected";
        }
    }

    /** Allows the write unchanged. */
    public static AdmissionResponse allow() {
        return new AdmissionResponse(true, 200, "", null, null, null);
    }

    /** Allows the write and applies {@code patch} to the object (mutating hooks). */
    public static AdmissionResponse allow(ArrayNode patch) {
        return new AdmissionResponse(true, 200, "", patch, null, null);
    }

    /** Rejects the write with status 403. */
    public static AdmissionResponse deny(String message) {
        return new AdmissionResponse(false, DEFAULT_DENY_CODE, message, null, null, null);
    }

    /** Rejects the write with the given error status, e.g. 422 for a validation failure. */
    public static AdmissionResponse deny(int code, String message) {
        return new AdmissionResponse(false, code, message, null, null, null);
    }

    /** Rejects the write with its own error code and status, e.g. {@code invalid_reference} with 422. */
    public static AdmissionResponse deny(ErrorCode error, int code, String message) {
        return new AdmissionResponse(false, code, message, null, error, null);
    }

    /** Rejects a write that belongs in {@code owningPlan}, an ancestor of the addressed plan (409). */
    public static AdmissionResponse denyInherited(String owningPlan, String message) {
        ErrorCode error = ErrorCode.INHERITED_OBJECT;
        return new AdmissionResponse(false, error.status(), message, null, error, owningPlan);
    }

    /** The same decision with another message (a hook's configured message overrides its own). */
    public AdmissionResponse withMessage(String replacement) {
        return new AdmissionResponse(allowed, code, replacement, patch, error, owningPlan);
    }
}
