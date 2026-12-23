package org.taskplan.server.admission.builtin;

import java.util.Objects;
import org.taskplan.server.admission.AdmissionHook;
import org.taskplan.server.admission.AdmissionRequest;
import org.taskplan.server.admission.AdmissionResponse;
import org.taskplan.server.security.Authorizer;
import org.taskplan.server.security.Principal;
import org.taskplan.server.security.Principals;
import org.taskplan.server.security.Verb;
import tools.jackson.databind.JsonNode;

/**
 * Built-in hook {@code review-approval-check} (PRD.md, D8 Human-in-the-loop review): a task whose label {@code review} is
 * {@code required} cannot move to {@code completed}, only a planner or an admin may set the label to
 * {@code approved}, so an agent cannot approve its own work, and only they may change or remove the label once it is set,
 * so an agent cannot lift the review. All rejections are 422.
 *
 * <p>A planner or admin is a principal holding {@link Verb#SET_PRIVILEGED_FIELDS} on {@code task}, which among the
 * built-in roles only {@code planner} and {@code admin} grant. A write with no principal, or by a system principal, is the
 * server acting for itself and may set, change or remove the label; the completion rule applies to every writer.
 * Validating: it never changes the object.
 */
public final class ReviewApprovalCheckHook implements AdmissionHook {

    /** Name the resource naming this hook uses ({@code builtin: review-approval-check}). */
    public static final String NAME = "review-approval-check";

    /** Type this hook guards. */
    static final String TASK_TYPE = "task";

    private static final String REVIEW_LABEL = "review";
    private static final String REQUIRED = "required";
    private static final String APPROVED = "approved";
    private static final String COMPLETED = "completed";

    private final Authorizer authorizer;

    /** @param authorizer decides whether the principal of the request may approve a review */
    public ReviewApprovalCheckHook(Authorizer authorizer) {
        this.authorizer = Objects.requireNonNull(authorizer, "authorizer");
    }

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
        if (!TASK_TYPE.equals(request.type()) || request.object() == null) {
            return AdmissionResponse.allow();
        }
        String review = reviewOf(request.object());
        String oldReview = reviewOf(request.oldObject());
        if (!Objects.equals(review, oldReview) && !mayApprove()) {
            // Once set, the label is the reviewer's: removing or replacing it would lift the completion rule.
            if (oldReview != null) {
                return AdmissionResponse.deny(422, "only a planner or an admin may change or remove the label review");
            }
            if (APPROVED.equals(review)) {
                return AdmissionResponse.deny(422, "only a planner or an admin may set the label review to approved");
            }
        }
        // A task that is already completed is not checked again, so unrelated edits of it keep working.
        if (REQUIRED.equals(review)
                && COMPLETED.equals(TaskClosing.text(request.object(), "status"))
                && !COMPLETED.equals(TaskClosing.text(request.oldObject(), "status"))) {
            return AdmissionResponse.deny(
                    422,
                    "review-pending: the task has the label review=required; a planner or an admin must set it to"
                            + " approved before the task can be completed");
        }
        return AdmissionResponse.allow();
    }

    private boolean mayApprove() {
        Principal principal = Principals.current().orElse(null);
        return principal == null
                || principal.kind() == Principal.PrincipalKind.SYSTEM
                || authorizer.allows(principal, TASK_TYPE, Verb.SET_PRIVILEGED_FIELDS);
    }

    /** The {@code review} label of a task, or null when there is no task or no such label. */
    private static String reviewOf(JsonNode task) {
        return task == null ? null : TaskClosing.text(task.get("labels"), REVIEW_LABEL);
    }
}
