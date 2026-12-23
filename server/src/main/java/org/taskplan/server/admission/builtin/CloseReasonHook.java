package org.taskplan.server.admission.builtin;

import org.taskplan.server.admission.AdmissionHook;
import org.taskplan.server.admission.AdmissionRequest;
import org.taskplan.server.admission.AdmissionResponse;
import tools.jackson.databind.JsonNode;

/**
 * Built-in hook {@code close-reason} (PRD.md, built-in hook table): a task moved to {@code completed} or {@code canceled}
 * needs a {@code closeReason}, and {@code closeReason: duplicate} needs a {@code duplicateOf}. Validating, so it never
 * changes the object; rejections are 422 and name the missing field.
 */
public final class CloseReasonHook implements AdmissionHook {

    /** Name the resource naming this hook uses ({@code builtin: close-reason}). */
    public static final String NAME = "close-reason";

    @Override
    public String name() {
        return NAME;
    }

    @Override
    public Phase phase() {
        return Phase.VALIDATING;
    }

    @Override
    public AdmissionResponse review(AdmissionRequest request) {
        if (!TaskClosing.checks(request, "closeReason", "duplicateOf")) {
            return AdmissionResponse.allow();
        }
        JsonNode task = request.object();
        String status = TaskClosing.statusOf(task);
        if (TaskClosing.blank(task, "closeReason")) {
            return AdmissionResponse.deny(
                    422,
                    "status is '" + status
                            + "' but closeReason is missing: set closeReason to done, wontdo or duplicate");
        }
        String closeReason = TaskClosing.text(task, "closeReason");
        if (!"done".equals(closeReason) && !"wontdo".equals(closeReason) && !"duplicate".equals(closeReason)) {
            return AdmissionResponse.deny(
                    422, "closeReason must be done, wontdo or duplicate, got '" + closeReason + "'");
        }
        if ("duplicate".equals(closeReason) && TaskClosing.blank(task, "duplicateOf")) {
            return AdmissionResponse.deny(
                    422,
                    "closeReason is duplicate but duplicateOf is missing: set duplicateOf to the id of the task this one duplicates");
        }
        return AdmissionResponse.allow();
    }
}
