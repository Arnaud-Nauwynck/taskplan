package org.taskplan.server.operators.ready;

import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.Set;
import org.taskplan.server.operators.dag.DagValidation;
import org.taskplan.server.operators.ready.DagIndex.TaskNode;

/**
 * The ready computation (PRD.md, Ready; PRD-technical.md, Ready-label). A task is ready when all of these hold:
 *
 * <ul>
 *   <li>its status is open: {@code backlog}, {@code unstarted} or {@code started}, where an absent status counts as
 *       {@code unstarted}. A started task is ready again once its lease is gone or expired (PRD.md, Claim semantics),
 *       unless it carries the {@code review} label: it then waits for its reviewer (PRD.md, D8);
 *   <li>it has no live lease: a lease with its id that is not expired;
 *   <li>every {@code blockedBy} predecessor is satisfied. A predecessor is satisfied when it is {@code completed}, or
 *       {@code canceled} with {@code closeReason: duplicate} (UC8: a duplicate closed out of the DAG unblocks its
 *       dependants). A missing predecessor (dangling id) is not satisfied, and neither is a predecessor canceled as
 *       {@code wontdo} or without a reason. Such a canceled predecessor also sets the dependant's label
 *       {@code blockedByCanceled=true};
 *   <li>its {@code notBefore}, when set, has passed (D11).
 * </ul>
 */
public final class ReadyRules {

    /** The label the operator maintains: {@code "true"} when ready, {@code "false"} or absent otherwise. */
    public static final String READY_LABEL = "ready";

    /** The label set to {@code "true"} on a task blocked by a canceled predecessor that does not satisfy the blocker rule. */
    public static final String BLOCKED_BY_CANCELED_LABEL = "blockedByCanceled";

    /** The human review label (PRD.md, D8). */
    private static final String REVIEW_LABEL = "review";

    private static final Set<String> OPEN = Set.of("backlog", "unstarted", "started");

    /**
     * The outcome for one task.
     *
     * @param ready whether the task is ready now
     * @param blockedByCanceled whether a canceled predecessor blocks the task
     * @param wakeAfter when not zero, the time until {@code notBefore}; the task is re-evaluated then
     */
    public record Decision(boolean ready, boolean blockedByCanceled, Duration wakeAfter) {}

    private ReadyRules() {}

    /** Evaluates {@code node} against the index at {@code now}. */
    public static Decision evaluate(TaskNode node, DagIndex index, Instant now) {
        if (!OPEN.contains(node.status())) {
            return new Decision(false, false, Duration.ZERO);
        }
        boolean satisfied = true;
        boolean blockedByCanceled = false;
        for (String blockerId : node.blockedBy()) {
            Optional<TaskNode> blocker = index.task(blockerId);
            if (blocker.isEmpty()) {
                satisfied = false;
                continue;
            }
            String status = blocker.get().status();
            if ("completed".equals(status)
                    || ("canceled".equals(status)
                            && "duplicate".equals(blocker.get().closeReason()))) {
                continue;
            }
            satisfied = false;
            if ("canceled".equals(status)) {
                blockedByCanceled = true;
            }
        }
        boolean leased = index.liveLease(node.id(), now).isPresent();
        Duration wakeAfter = Duration.ZERO;
        boolean deferred = node.notBefore() != null && now.isBefore(node.notBefore());
        // an unreadable notBefore never passes: there is no time to wake at
        if (deferred && !DagIndex.NEVER.equals(node.notBefore())) {
            wakeAfter = Duration.between(now, node.notBefore());
        }
        // a task with a DAG error (dangling reference or cycle, see the DAG validator) is never ready
        boolean dagBroken = node.resource().labels().containsKey(DagValidation.LABEL);
        // D8: a started task under review is finished work, not abandoned work
        boolean inReview =
                "started".equals(node.status()) && node.resource().labels().containsKey(REVIEW_LABEL);
        boolean ready = satisfied && !leased && !deferred && !dagBroken && !inReview;
        return new Decision(ready, blockedByCanceled, wakeAfter);
    }
}
