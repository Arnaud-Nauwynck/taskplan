package org.taskplan.cli.vcs;

import java.util.ArrayList;
import java.util.List;
import tools.jackson.databind.JsonNode;

/**
 * The task updates that a recorded GitHub webhook payload asks for (PRD.md, VCS linkage). Pure: no network and no server, so
 * the mapping is tested with recorded payloads.
 *
 * <ul>
 *   <li>{@code pull_request} with action {@code closed} and {@code merged} true: every {@code Taskplan:} trailer of the pull
 *       request body gets a comment linking the pull request; every {@code Closes:} trailer closes that task, with the output
 *       summary from the PR title and body, the output files given by the caller (the PR file list is not in the webhook
 *       payload) and an {@code outputRefs} entry of kind {@code pullRequest}.
 *   <li>{@code push}: every commit whose message carries a {@code Taskplan:} trailer gets a comment linking the commit. Pushes
 *       never close tasks: closing belongs to the merged pull request.
 * </ul>
 *
 * <p>Any other event, or a pull request that is not merged, yields no updates.
 */
public final class VcsEvents {

    /** Webhook event name of pull request activity. */
    public static final String PULL_REQUEST = "pull_request";

    /** Webhook event name of pushes. */
    public static final String PUSH = "push";

    /** One update of a task: a comment, or a close. */
    public sealed interface Op permits Comment, Close {}

    /** Add a comment to the task. */
    public record Comment(String taskId, String body) implements Op {}

    /** Close the task as completed, with its outputs. {@code prUrl} may be empty. */
    public record Close(String taskId, String summary, List<String> files, String prUrl) implements Op {}

    private VcsEvents() {}

    /**
     * The updates for one webhook delivery.
     *
     * @param event the {@code X-GitHub-Event} name
     * @param payload the webhook JSON body
     * @param prFiles the repo-relative files of the pull request (used only for a merged pull request)
     */
    public static List<Op> plan(String event, JsonNode payload, List<String> prFiles) {
        List<Op> ops = new ArrayList<>();
        if (PULL_REQUEST.equals(event)) {
            planPullRequest(payload, prFiles, ops);
        } else if (PUSH.equals(event)) {
            planPush(payload, ops);
        }
        return ops;
    }

    private static void planPullRequest(JsonNode payload, List<String> prFiles, List<Op> ops) {
        JsonNode pr = payload.path("pull_request");
        if (!"closed".equals(payload.path("action").asString())
                || !pr.path("merged").asBoolean(false)) {
            return;
        }
        String url = pr.path("html_url").asString();
        String number = pr.path("number").asString();
        String title = pr.path("title").asString();
        String body = pr.path("body").asString("");
        String link = "Pull request [#" + number + "](" + url + ") merged: " + title;
        for (String id : VcsTrailers.values(body, VcsTrailers.TASKPLAN)) {
            ops.add(new Comment(id, link));
        }
        for (String id : VcsTrailers.values(body, VcsTrailers.CLOSES)) {
            String summary = body.isBlank() ? title : title + "\n\n" + body.strip();
            ops.add(new Close(id, summary, List.copyOf(prFiles), url));
        }
    }

    private static void planPush(JsonNode payload, List<Op> ops) {
        String branch = payload.path("ref").asString("").replaceFirst("^refs/heads/", "");
        for (JsonNode commit : payload.path("commits")) {
            String message = commit.path("message").asString("");
            String sha = commit.path("id").asString("");
            String shortSha = sha.length() > 7 ? sha.substring(0, 7) : sha;
            String subject = message.lines().findFirst().orElse("");
            String link = "Commit [" + shortSha + "](" + commit.path("url").asString("") + ") pushed to " + branch
                    + ": " + subject;
            for (String id : VcsTrailers.values(message, VcsTrailers.TASKPLAN)) {
                ops.add(new Comment(id, link));
            }
        }
    }
}
