package org.taskplan.cli.cmd;

import static org.taskplan.cli.cmd.ResourceVerbs.canonicalId;
import static org.taskplan.cli.cmd.ResourceVerbs.invalidInput;
import static org.taskplan.cli.cmd.ResourceVerbs.readInput;
import static org.taskplan.cli.cmd.ResourceVerbs.resourcePath;

import java.io.IOException;
import java.time.LocalDate;
import java.util.concurrent.Callable;
import org.taskplan.cli.TaskplanCommand;
import org.taskplan.cli.client.ApiResult;
import org.taskplan.cli.cmd.ResourceVerbs.Context;
import org.taskplan.cli.cmd.ResourceVerbs.PlanResult;
import org.taskplan.cli.ids.ShortIds;
import org.taskplan.client.Json;
import picocli.CommandLine.Command;
import picocli.CommandLine.Model.CommandSpec;
import picocli.CommandLine.Option;
import picocli.CommandLine.Parameters;
import picocli.CommandLine.ParentCommand;
import picocli.CommandLine.Spec;
import tools.jackson.databind.node.ObjectNode;

/**
 * {@code taskplan unclaim <id> [--comment TEXT|-]} (PRD.md, Claim semantics). The calls it makes, in order:
 *
 * <ol>
 *   <li>one {@code PATCH} of the task to {@code status: unstarted}. It runs while the lease is still held, because the
 *       {@code task-holder-check} hook only lets the holder change the status of a claimed task; a 409 here means another
 *       agent holds the claim (exit 3);
 *   <li>one {@code DELETE} of the lease with the task id. A 404 means there was no claim (for example it expired) and is not
 *       an error;
 *   <li>when {@code --comment} is given: one {@code POST} to the {@code comment} type, kind {@code comment}. It runs last so
 *       that a failed release can be retried without the handoff note being written twice. This is a third call beyond the
 *       two of PRD.md, and it is documented as such.
 * </ol>
 *
 * <p>For a task inherited from an ancestor plan the patch answers 409 {@code inherited_object}; it is sent again to
 * {@code owningPlan}, and the lease and the comment are addressed there too.
 *
 * <p>Stdout carries the task as it is after the status change. A failing step ends the command with its exit code; the task
 * may already be unstarted when a later step fails.
 */
@Command(
        name = "unclaim",
        description = "Release a task: status unstarted, delete the lease; --comment adds a handoff note.")
public final class UnclaimCommand implements Callable<Integer> {

    /** The comment type, which carries the optional handoff note. */
    static final String COMMENT_TYPE = "comment";

    /** The lease type: a claim on a task, named by the task id. */
    static final String LEASE_TYPE = "lease";

    @ParentCommand
    TaskplanCommand root;

    @Spec
    CommandSpec spec;

    @Parameters(index = "0", paramLabel = "<id>", description = "Task id (short forms accepted).")
    String id;

    @Option(
            names = "--comment",
            paramLabel = "<text|->",
            description = "Handoff note added as a comment; - reads stdin.")
    String comment;

    @Override
    public Integer call() {
        Context ctx = Context.of(root, spec);
        String canonical;
        try {
            canonical = canonicalId(ClaimCommand.TASK_TYPE, id, LocalDate.now());
        } catch (IllegalArgumentException e) {
            return ctx.emit(ShortIds.invalidProblem(e));
        }
        String commentText;
        try {
            commentText = comment == null ? null : "-".equals(comment) ? readInput("-") : comment;
        } catch (IOException e) {
            return ctx.emit(invalidInput("cannot read comment: " + e.getMessage()));
        }

        PlanResult patched = ResourceVerbs.onOwningPlan(
                ctx.plan(), plan -> ClaimCommand.patchStatus(ctx.client(), plan, canonical, "unstarted"));
        ApiResult task = patched.result();
        if (!isSuccess(task)) {
            return ctx.emit(task);
        }

        ApiResult lease = ctx.client().send("DELETE", resourcePath(patched.plan(), LEASE_TYPE, canonical), null);
        if (!isSuccess(lease) && lease.status() != 404) {
            return ctx.emit(lease);
        }

        if (commentText != null) {
            ObjectNode body = Json.mapper().createObjectNode();
            body.put("task", canonical);
            body.put("kind", "comment");
            body.put("body", commentText);
            ApiResult created = ctx.client()
                    .send("POST", resourcePath(patched.plan(), COMMENT_TYPE, null), Json.write(body, false));
            if (!isSuccess(created)) {
                return ctx.emit(created);
            }
        }
        return ctx.emit(task);
    }

    private static boolean isSuccess(ApiResult result) {
        return result.status() >= 200 && result.status() < 300;
    }
}
