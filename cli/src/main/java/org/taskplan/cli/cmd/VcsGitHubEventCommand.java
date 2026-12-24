package org.taskplan.cli.cmd;

import static org.taskplan.cli.cmd.ResourceVerbs.canonicalId;
import static org.taskplan.cli.cmd.ResourceVerbs.invalidInput;
import static org.taskplan.cli.cmd.ResourceVerbs.readInput;
import static org.taskplan.cli.cmd.ResourceVerbs.resourcePath;

import java.io.IOException;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import org.taskplan.cli.client.ApiResult;
import org.taskplan.cli.cmd.ResourceVerbs.Context;
import org.taskplan.cli.ids.ShortIds;
import org.taskplan.cli.vcs.VcsEvents;
import org.taskplan.client.Json;
import picocli.CommandLine.Command;
import picocli.CommandLine.Model.CommandSpec;
import picocli.CommandLine.Option;
import picocli.CommandLine.Parameters;
import picocli.CommandLine.ParentCommand;
import picocli.CommandLine.Spec;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * {@code taskplan vcs github-event --event <pull_request|push> [<payload-file|->] [--files <path>...] --plan <p>}: applies a
 * GitHub webhook payload (as recorded by GitHub, one JSON body) to the tasks it names. The rules are in {@link VcsEvents}:
 * a merged pull request closes the tasks of its {@code Closes:} trailers with its title, body and {@code --files}, and comments
 * on the tasks of its {@code Taskplan:} trailers; a push comments on the tasks of its commits' {@code Taskplan:} trailers.
 *
 * <p>The calls are one {@code POST} of a {@code comment} per comment and one merge-patch {@code PATCH} of the task per close,
 * in payload order. A failing call ends the command with its exit code. Stdout carries {@code {"applied": [{"op", "task"}]}}.
 *
 * <p>The payload does not carry the pull request's file list, so the caller passes it with {@code --files}.
 */
@Command(
        name = "github-event",
        description = "Apply a recorded GitHub webhook payload (pull_request or push) to the tasks its trailers name.")
public final class VcsGitHubEventCommand implements Callable<Integer> {

    private static final String MERGE_PATCH = "application/merge-patch+json";

    @ParentCommand
    VcsCommand group;

    @Spec
    CommandSpec spec;

    @Option(
            names = "--event",
            paramLabel = "<pull_request|push>",
            required = true,
            description = "The X-GitHub-Event name of the payload.")
    String event;

    @Parameters(
            index = "0",
            arity = "0..1",
            paramLabel = "<payload-file|->",
            description = "Webhook JSON; - reads stdin.")
    String payloadFile;

    @Option(
            names = "--files",
            paramLabel = "<path>",
            arity = "1..*",
            description = "Repo-relative output files of a merged pull request; repeatable.")
    List<String> files = new ArrayList<>();

    @Override
    public Integer call() {
        Context ctx = Context.of(group.root, spec);
        if (!VcsEvents.PULL_REQUEST.equals(event) && !VcsEvents.PUSH.equals(event)) {
            return ctx.emit(invalidInput("--event must be pull_request or push, not " + event));
        }
        JsonNode payload;
        try {
            payload = Json.mapper().readTree(readInput(payloadFile == null ? "-" : payloadFile));
        } catch (IOException e) {
            return ctx.emit(invalidInput("cannot read webhook payload: " + e.getMessage()));
        } catch (RuntimeException e) {
            return ctx.emit(invalidInput("webhook payload is not JSON: " + e.getMessage()));
        }

        List<VcsEvents.Op> ops = VcsEvents.plan(event, payload, files);
        ArrayNode applied = Json.mapper().createArrayNode();
        for (VcsEvents.Op op : ops) {
            ApiResult result;
            ObjectNode entry = Json.mapper().createObjectNode();
            try {
                if (op instanceof VcsEvents.Comment comment) {
                    entry.put("op", "comment");
                    entry.put("task", canonical(comment.taskId()));
                    result = postComment(ctx, comment);
                } else if (op instanceof VcsEvents.Close close) {
                    entry.put("op", "close");
                    entry.put("task", canonical(close.taskId()));
                    result = patchClose(ctx, close);
                } else {
                    continue;
                }
            } catch (IllegalArgumentException e) {
                return ctx.emit(ShortIds.invalidProblem(e));
            }
            if (!isSuccess(result)) {
                return ctx.emit(result);
            }
            applied.add(entry);
        }
        ObjectNode out = Json.mapper().createObjectNode();
        out.set("applied", applied);
        return ctx.emit(new ApiResult(200, Json.write(out, false)));
    }

    private static String canonical(String taskId) {
        return canonicalId(CloseCommand.TYPE, taskId, LocalDate.now());
    }

    private static ApiResult postComment(Context ctx, VcsEvents.Comment comment) {
        ObjectNode body = Json.mapper().createObjectNode();
        body.put("task", canonical(comment.taskId()));
        body.put("kind", "comment");
        body.put("body", comment.body());
        return ctx.client()
                .send("POST", resourcePath(ctx.plan(), CloseCommand.COMMENT_TYPE, null), Json.write(body, false));
    }

    private static ApiResult patchClose(Context ctx, VcsEvents.Close close) {
        ObjectNode patch = Json.mapper().createObjectNode();
        patch.put("status", "completed");
        patch.put("closeReason", "done");
        patch.put("outputSummary", close.summary());
        ArrayNode outputFiles = patch.putArray("outputFiles");
        close.files().forEach(outputFiles::add);
        if (!close.prUrl().isEmpty()) {
            ArrayNode refs = patch.putArray("outputRefs");
            ObjectNode ref = refs.addObject();
            ref.put("kind", "pullRequest");
            ref.put("ref", close.prUrl());
        }
        String taskId = canonical(close.taskId());
        String body = Json.write(patch, false);
        return ResourceVerbs.onOwningPlan(
                        ctx.plan(),
                        plan -> ctx.client()
                                .send("PATCH", resourcePath(plan, CloseCommand.TYPE, taskId), body, MERGE_PATCH))
                .result();
    }

    private static boolean isSuccess(ApiResult result) {
        return result.status() >= 200 && result.status() < 300;
    }
}
