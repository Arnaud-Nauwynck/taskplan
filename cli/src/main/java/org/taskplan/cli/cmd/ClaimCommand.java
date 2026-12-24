package org.taskplan.cli.cmd;

import static org.taskplan.cli.cmd.ResourceVerbs.canonicalId;
import static org.taskplan.cli.cmd.ResourceVerbs.invalidInput;
import static org.taskplan.cli.cmd.ResourceVerbs.resourcePath;

import java.time.DateTimeException;
import java.time.Duration;
import java.time.LocalDate;
import java.util.Map;
import java.util.concurrent.Callable;
import org.taskplan.cli.TaskplanCommand;
import org.taskplan.cli.client.ApiClient;
import org.taskplan.cli.client.ApiResult;
import org.taskplan.cli.cmd.ResourceVerbs.Context;
import org.taskplan.cli.ids.ShortIds;
import org.taskplan.client.Json;
import picocli.CommandLine.Command;
import picocli.CommandLine.Model.CommandSpec;
import picocli.CommandLine.Option;
import picocli.CommandLine.Parameters;
import picocli.CommandLine.ParentCommand;
import picocli.CommandLine.Spec;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * {@code taskplan claim <id> [--ttl 30m] [--renew]} (PRD.md, Claim semantics). The agent name comes from the global
 * {@code --agent} option (or {@code TASKPLAN_AGENT}, or the config file).
 *
 * <p>A claim makes these calls, in order:
 *
 * <ol>
 *   <li>one {@code POST} of a {@code lease} whose id is the task id, with {@code resourceType: task}, the agent and the
 *       {@code ttl}. The server stamps the holder and {@code expireTime}; the lease id is the lock, so a second claim gets
 *       409 (exit 3). On 409 the current lease is added to the problem document as {@code lease};
 *   <li>one {@code PATCH} of the task to {@code status: started}. Status changes are only allowed to the lease holder, which
 *       is why the lease comes first. If this patch fails, the lease just created is released, so the task is not left held
 *       without being started.
 * </ol>
 *
 * <p>A task inherited from an ancestor plan is claimed in the plan that owns it: when the lease {@code POST} answers 409
 * {@code inherited_object}, it is sent again, followed by the patch, in {@code owningPlan}. {@code --renew} patches the lease
 * in its own plan.
 *
 * <p>Stdout carries the lease JSON (holder, {@code expireTime}, ...).
 *
 * <p>{@code --renew} extends a lease the caller holds: one {@code GET} of the lease, to read its version and stored
 * {@code ttl}, then one merge-patch of the lease with {@code ttl} (the {@code --ttl} value, else the stored one) and
 * {@code If-Match}. The server recomputes {@code expireTime}; a non-holder gets 409, an expired lease 404.
 */
@Command(name = "claim", description = "Claim a task (lease + status started); --renew extends the lease you hold.")
public final class ClaimCommand implements Callable<Integer> {

    /** The resource type of a claim: the task. */
    static final String TASK_TYPE = "task";

    /** The lease type: a claim on a task, named by the task id. */
    static final String LEASE_TYPE = "lease";

    static final String MERGE_PATCH = "application/merge-patch+json";

    @ParentCommand
    TaskplanCommand root;

    @Spec
    CommandSpec spec;

    @Parameters(index = "0", paramLabel = "<id>", description = "Task id (short forms accepted).")
    String id;

    @Option(
            names = "--ttl",
            paramLabel = "<duration>",
            description = "Lease lifetime: 30m, 2h, 90s, 1d or an ISO 8601 duration (default: the server's default).")
    String ttl;

    @Option(names = "--renew", description = "Extend the lease this agent holds instead of claiming the task.")
    boolean renew;

    @Override
    public Integer call() {
        Context ctx = Context.of(root, spec);
        String canonical;
        try {
            canonical = canonicalId(TASK_TYPE, id, LocalDate.now());
        } catch (IllegalArgumentException e) {
            return ctx.emit(ShortIds.invalidProblem(e));
        }
        String isoTtl;
        try {
            isoTtl = ttl == null ? null : toIsoDuration(ttl);
        } catch (IllegalArgumentException e) {
            return ctx.emit(invalidInput(e.getMessage()));
        }
        String agent = root.config().agent();
        return ctx.emit(renew ? renew(ctx, canonical, isoTtl) : claim(ctx, ctx.plan(), canonical, isoTtl, agent));
    }

    /** Creates the lease, then marks the task started; releases the lease again if the status change fails. */
    private ApiResult claim(Context ctx, String plan, String taskId, String isoTtl, String agent) {
        ObjectNode body = Json.mapper().createObjectNode();
        body.put("id", taskId);
        body.put("resourceType", TASK_TYPE);
        if (agent != null) {
            body.put("agent", agent);
        }
        if (isoTtl != null) {
            body.put("ttl", isoTtl);
        }
        String leasePath = resourcePath(plan, LEASE_TYPE, taskId);
        ApiResult lease = ctx.client().send("POST", resourcePath(plan, LEASE_TYPE, null), Json.write(body, false));
        // An inherited task: the server refuses its lease here, and the claim is made in the plan that owns it.
        String owner = ResourceVerbs.owningPlan(lease);
        if (owner != null) {
            return claim(ctx, owner, taskId, isoTtl, agent);
        }
        if (lease.status() == 409) {
            return withCurrentLease(ctx.client(), leasePath, lease);
        }
        if (!isSuccess(lease)) {
            return lease;
        }
        ApiResult started = patchStatus(ctx.client(), plan, taskId, "started");
        if (!isSuccess(started)) {
            ctx.client().send("DELETE", leasePath, null);
            return started;
        }
        return lease;
    }

    /** Extends the lease this agent holds: GET for version and stored ttl, then merge-patch with If-Match. */
    private ApiResult renew(Context ctx, String taskId, String isoTtl) {
        String leasePath = resourcePath(ctx.plan(), LEASE_TYPE, taskId);
        ApiResult current = ctx.client().send("GET", leasePath, null);
        if (!isSuccess(current)) {
            return current;
        }
        JsonNode lease = Json.mapper().readTree(current.body());
        ObjectNode patch = Json.mapper().createObjectNode();
        if (isoTtl != null) {
            patch.put("ttl", isoTtl);
        } else if (lease.path("ttl").isString()) {
            patch.put("ttl", lease.path("ttl").stringValue());
        }
        Map<String, String> headers = Map.of();
        JsonNode version = lease.get("version");
        if (version != null && version.isIntegralNumber()) {
            headers = Map.of("If-Match", "\"" + version.asString() + "\"");
        }
        // The lease of an inherited task is read from its ancestor plan, and is renewed there.
        String owningPath = resourcePath(lease.path("plan").asString(ctx.plan()), LEASE_TYPE, taskId);
        return ctx.client().send("PATCH", owningPath, Json.write(patch, false), MERGE_PATCH, headers);
    }

    /** Sets the task status by merge-patch; shared with {@code unclaim}. */
    static ApiResult patchStatus(ApiClient client, String plan, String taskId, String status) {
        ObjectNode patch = Json.mapper().createObjectNode();
        patch.put("status", status);
        return client.send("PATCH", resourcePath(plan, TASK_TYPE, taskId), Json.write(patch, false), MERGE_PATCH);
    }

    /** Adds the current lease, when it can be read, to a 409 problem document so the holder is visible. */
    private static ApiResult withCurrentLease(ApiClient client, String leasePath, ApiResult conflict) {
        ApiResult current = client.send("GET", leasePath, null);
        if (!isSuccess(current)) {
            return conflict;
        }
        JsonNode problem = Json.mapper().readTree(conflict.body());
        if (!(problem instanceof ObjectNode object)) {
            return conflict;
        }
        object.set("lease", Json.mapper().readTree(current.body()));
        return new ApiResult(conflict.status(), Json.write(object, false));
    }

    /**
     * Converts a {@code --ttl} value to an ISO 8601 duration: {@code <n>s|m|h|d} (for example {@code 30m}) or an ISO 8601
     * duration starting with {@code P}. The result must be positive.
     *
     * @throws IllegalArgumentException for any other value
     */
    static String toIsoDuration(String value) {
        String v = value.strip();
        try {
            Duration duration;
            if (v.matches("(?i)\\d+[smhd]")) {
                long amount = Long.parseLong(v.substring(0, v.length() - 1));
                duration = switch (Character.toLowerCase(v.charAt(v.length() - 1))) {
                    case 's' -> Duration.ofSeconds(amount);
                    case 'm' -> Duration.ofMinutes(amount);
                    case 'h' -> Duration.ofHours(amount);
                    default -> Duration.ofDays(amount);
                };
            } else if (v.regionMatches(true, 0, "P", 0, 1)) {
                duration = Duration.parse(v);
            } else {
                throw new IllegalArgumentException("--ttl must be like 30m, 2h, 1d or an ISO 8601 duration: " + value);
            }
            if (duration.isZero() || duration.isNegative()) {
                throw new IllegalArgumentException("--ttl must be positive: " + value);
            }
            return duration.toString();
        } catch (ArithmeticException | DateTimeException | NumberFormatException e) {
            throw new IllegalArgumentException("--ttl is not a valid duration: " + value, e);
        }
    }

    private static boolean isSuccess(ApiResult result) {
        return result.status() >= 200 && result.status() < 300;
    }
}
