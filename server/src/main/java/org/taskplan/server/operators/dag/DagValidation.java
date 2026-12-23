package org.taskplan.server.operators.dag;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.taskplan.server.core.PlanPath;
import org.taskplan.server.operators.ready.DagIndex;
import org.taskplan.server.operators.ready.DagIndex.TaskNode;

/**
 * The checks of the DAG validator operator (PRD.md, Built-in operators; PRD-technical.md, DAG validator): for one task, the
 * problem that the {@code dagError} label reports, if any. Pure: it reads the index only.
 *
 * <ul>
 *   <li>{@link #CYCLE}: the task is on a cycle of {@code blockedBy} edges, or of {@code parent} edges (each graph is checked
 *       separately, as {@code dag-cycle-check} does at write time);
 *   <li>{@link #DANGLING}: a {@code blockedBy} or {@code parent} id names a task that does not exist, or a task that is not
 *       visible from the task's plan (the same plan or an ancestor).
 * </ul>
 *
 * <p>A cycle takes precedence over dangling references, since the label holds one value.
 */
public final class DagValidation {

    /** The label the operator maintains: {@code dangling} or {@code cycle}, absent when the task is valid. */
    public static final String LABEL = "dagError";

    /** Label value: a {@code blockedBy} or {@code parent} reference names a missing or invisible task. */
    public static final String DANGLING = "dangling";

    /** Label value: the task is on a cycle. */
    public static final String CYCLE = "cycle";

    /**
     * The problem of one task.
     *
     * @param kind {@link #DANGLING} or {@link #CYCLE}
     * @param message the explanation written in the comment
     * @param cycle for a cycle, the ids on the cycle that was found (the task first); empty for dangling references
     */
    public record Finding(String kind, String message, List<String> cycle) {}

    private DagValidation() {}

    /** The problem of {@code node}, or null when the task is valid. */
    public static Finding check(TaskNode node, DagIndex index) {
        List<String> blockedByCycle = cycleThrough(node.id(), node.blockedBy(), index);
        if (!blockedByCycle.isEmpty()) {
            return new Finding(
                    CYCLE, "task is on a blockedBy cycle: " + String.join(" -> ", blockedByCycle), blockedByCycle);
        }
        List<String> parentCycle = parentCycle(node, index);
        if (!parentCycle.isEmpty()) {
            return new Finding(CYCLE, "task is on a parent cycle: " + String.join(" -> ", parentCycle), parentCycle);
        }
        List<String> problems = new ArrayList<>();
        for (String blocker : node.blockedBy()) {
            String reason = referenceProblem(node, blocker, index);
            if (reason != null) {
                problems.add("blockedBy " + blocker + " " + reason);
            }
        }
        if (node.parent() != null) {
            String reason = referenceProblem(node, node.parent(), index);
            if (reason != null) {
                problems.add("parent " + node.parent() + " " + reason);
            }
        }
        if (problems.isEmpty()) {
            return null;
        }
        return new Finding(DANGLING, String.join("; ", problems), List.of());
    }

    /**
     * A cycle through {@code start} along {@code blockedBy} edges, as its members in order, {@code start} first, or empty
     * when {@code start} is on no cycle. {@code firstHops} are the blockers of {@code start}.
     */
    static List<String> cycleThrough(String start, List<String> firstHops, DagIndex index) {
        Map<String, String> previous = new HashMap<>();
        Set<String> seen = new HashSet<>();
        seen.add(start);
        Deque<String> queue = new ArrayDeque<>();
        for (String hop : firstHops) {
            if (hop.equals(start)) {
                return List.of(start);
            }
            if (seen.add(hop)) {
                previous.put(hop, start);
                queue.add(hop);
            }
        }
        while (!queue.isEmpty()) {
            String current = queue.poll();
            Optional<TaskNode> node = index.task(current);
            if (node.isEmpty()) {
                continue;
            }
            for (String next : node.get().blockedBy()) {
                if (next.equals(start)) {
                    return pathBack(start, current, previous);
                }
                if (seen.add(next)) {
                    previous.put(next, current);
                    queue.add(next);
                }
            }
        }
        return List.of();
    }

    /** The path start, ..., current, read back through {@code previous}. */
    private static List<String> pathBack(String start, String current, Map<String, String> previous) {
        Deque<String> path = new ArrayDeque<>();
        String node = current;
        while (node != null && !node.equals(start)) {
            path.addFirst(node);
            node = previous.get(node);
        }
        List<String> result = new ArrayList<>();
        result.add(start);
        result.addAll(path);
        return result;
    }

    /** The cycle along {@code parent} edges through the task, or empty. Walks up the parent chain. */
    private static List<String> parentCycle(TaskNode node, DagIndex index) {
        List<String> chain = new ArrayList<>();
        chain.add(node.id());
        Set<String> seen = new HashSet<>();
        seen.add(node.id());
        String current = node.parent();
        while (current != null) {
            if (current.equals(node.id())) {
                return chain;
            }
            if (!seen.add(current)) {
                return List.of();
            }
            chain.add(current);
            current = index.task(current).map(TaskNode::parent).orElse(null);
        }
        return List.of();
    }

    /** Why the reference to {@code refId} is broken, or null when it names a visible task. */
    private static String referenceProblem(TaskNode node, String refId, DagIndex index) {
        Optional<TaskNode> ref = index.task(refId);
        if (ref.isEmpty()) {
            return "does not exist";
        }
        String refPlan = ref.get().resource().plan();
        if (!PlanPath.isAncestorOrSelf(refPlan, node.resource().plan())) {
            return "is not visible from plan " + node.resource().plan();
        }
        return null;
    }
}
