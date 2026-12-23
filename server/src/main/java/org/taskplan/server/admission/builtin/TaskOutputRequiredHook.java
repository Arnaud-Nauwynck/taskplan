package org.taskplan.server.admission.builtin;

import org.taskplan.server.admission.AdmissionHook;
import org.taskplan.server.admission.AdmissionRequest;
import org.taskplan.server.admission.AdmissionResponse;
import tools.jackson.databind.JsonNode;

/**
 * Built-in hook {@code task-output-required} (PRD.md, Built-in type: task): moving a task to {@code completed} or
 * {@code canceled} needs a non-empty {@code outputSummary} and an {@code outputFiles} list (which may be empty). These
 * fields are the hand-off to dependent tasks. Validating; rejections are 422 and name the missing field.
 */
public final class TaskOutputRequiredHook implements AdmissionHook {

    /** Name the resource naming this hook uses ({@code builtin: task-output-required}). */
    public static final String NAME = "task-output-required";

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
        if (!TaskClosing.checks(request, "outputSummary", "outputFiles")) {
            return AdmissionResponse.allow();
        }
        JsonNode task = request.object();
        String status = TaskClosing.statusOf(task);
        if (TaskClosing.blank(task, "outputSummary")) {
            return AdmissionResponse.deny(
                    422,
                    "status is '" + status
                            + "' but outputSummary is missing or empty: write a non-empty Markdown summary of what was done,"
                            + " decisions taken and follow-ups");
        }
        JsonNode files = task.get("outputFiles");
        if (files == null || !files.isArray()) {
            return AdmissionResponse.deny(
                    422,
                    "status is '" + status
                            + "' but outputFiles is missing: set it to a list of repo-relative paths (may be empty)");
        }
        return AdmissionResponse.allow();
    }
}
