package org.taskplan.server.admission.builtin;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.taskplan.server.admission.AdmissionHook;
import org.taskplan.server.admission.AdmissionRequest;
import org.taskplan.server.admission.AdmissionResponse;
import org.taskplan.server.core.ErrorCode;
import org.taskplan.server.core.PlanPath;
import org.taskplan.server.core.Resource;
import org.taskplan.server.core.ResourceKey;
import org.taskplan.server.core.ResourceStore;
import org.taskplan.server.operators.ready.DagIndex;
import org.taskplan.server.operators.ready.DagIndex.TaskNode;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * Built-in hook {@code dag-cycle-check} (PRD.md, built-in hook table; decision taskplan-hde.6): a task write may not create a
 * cycle. Each {@code blockedBy} entry the write adds must not lead back to the task through the {@code blockedBy} edges, and the
 * {@code parent} it sets must not lead back to the task through the parent chain. A self-reference is a cycle of length one.
 * A rejection is 422 {@code cycle} and names the cycle path, such as {@code a -> b -> a}.
 *
 * <p>The graph is read from the store, from the task's plan and its ancestors (the only plans a reference may point to),
 * never from an informer cache. Only the edges the write adds are checked, as for {@link ReferenceVisibilityHook}: a cycle
 * that already exists is not blamed on an unrelated edit. The hook runs again inside the store's write serialization
 * ({@link AdmissionHook#atCommit()}), so two concurrent writes cannot close a cycle together.
 *
 * <p>Validating: it never changes the object.
 */
public final class DagCycleCheckHook implements AdmissionHook {

    /** Name the resource naming this hook uses ({@code builtin: dag-cycle-check}). */
    public static final String NAME = "dag-cycle-check";

    /** The task type, the only type whose edges are checked. */
    static final String TASK_TYPE = "task";

    private static final String BLOCKED_BY = "blockedBy";
    private static final String PARENT = "parent";

    private final ResourceStore store;

    /**
     * @param store holds the task graph the check walks
     */
    public DagCycleCheckHook(ResourceStore store) {
        this.store = Objects.requireNonNull(store, "store");
    }

    @Override
    public boolean atCommit() {
        return true;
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
        String id = request.id();

        Set<String> oldBlockers = idsOf(request.oldObject(), BLOCKED_BY);
        for (String blocker : idsOf(request.object(), BLOCKED_BY)) {
            if (oldBlockers.contains(blocker)) {
                continue;
            }
            Optional<List<String>> path = findPath(blocker, id, task -> blockersOf(request.plan(), task));
            if (path.isPresent()) {
                return cycle(BLOCKED_BY, id, path.get());
            }
        }

        String parent = textOf(request.object(), PARENT);
        if (parent != null && !parent.equals(textOf(request.oldObject(), PARENT))) {
            Optional<List<String>> path = findPath(parent, id, task -> parentOf(request.plan(), task));
            if (path.isPresent()) {
                return cycle(PARENT, id, path.get());
            }
        }
        return AdmissionResponse.allow();
    }

    /**
     * The cycle {@code id -> ...} for a new edge of {@code field}: {@code path} starts at the new target of the edge and ends at
     * {@code id}, so the cycle is {@code id} followed by {@code path}.
     */
    private static AdmissionResponse cycle(String field, String id, List<String> path) {
        List<String> cycle = new ArrayList<>(path.size() + 1);
        cycle.add(id);
        cycle.addAll(path);
        String rendered = cycle.stream().collect(Collectors.joining(" -> "));
        return AdmissionResponse.deny(
                ErrorCode.CYCLE, 422, "reference '" + field + "' would create a cycle: " + rendered);
    }

    /**
     * A walk from {@code start} through {@code successors} to {@code target}. The result is the path from {@code start} to
     * {@code target}, both included, or empty when {@code target} is not reachable. A node is visited once, so a cycle that
     * already exists does not loop the walk.
     */
    static Optional<List<String>> findPath(String start, String target, Function<String, List<String>> successors) {
        if (start.equals(target)) {
            return Optional.of(List.of(target));
        }
        Map<String, String> cameFrom = new HashMap<>();
        Set<String> visited = new LinkedHashSet<>();
        Deque<String> stack = new ArrayDeque<>();
        visited.add(start);
        stack.push(start);
        while (!stack.isEmpty()) {
            String node = stack.pop();
            for (String next : successors.apply(node)) {
                if (!visited.add(next)) {
                    continue;
                }
                cameFrom.put(next, node);
                if (next.equals(target)) {
                    return Optional.of(pathTo(next, start, cameFrom));
                }
                stack.push(next);
            }
        }
        return Optional.empty();
    }

    /** The path from {@code start} to {@code end} by the walk's predecessor links. */
    private static List<String> pathTo(String end, String start, Map<String, String> cameFrom) {
        List<String> path = new ArrayList<>();
        String node = end;
        path.add(node);
        while (!node.equals(start)) {
            node = cameFrom.get(node);
            path.add(node);
        }
        List<String> ordered = new ArrayList<>(path.size());
        for (int i = path.size() - 1; i >= 0; i--) {
            ordered.add(path.get(i));
        }
        return ordered;
    }

    private List<String> blockersOf(String plan, String taskId) {
        return task(plan, taskId).map(TaskNode::blockedBy).orElse(List.of());
    }

    private List<String> parentOf(String plan, String taskId) {
        return task(plan, taskId).map(TaskNode::parent).map(List::of).orElse(List.of());
    }

    /** The stored task with this id as seen from {@code plan}: its own or an ancestor's. */
    private Optional<TaskNode> task(String plan, String taskId) {
        for (String candidate : PlanPath.ancestorsOrSelf(plan)) {
            Optional<Resource> found = store.get(new ResourceKey(TASK_TYPE, candidate, taskId));
            if (found.isPresent()) {
                return found.map(DagIndex::toNode);
            }
        }
        return Optional.empty();
    }

    /** The ids a list field holds in a wire-form object, in order. Empty when the object or the field is absent. */
    private static Set<String> idsOf(ObjectNode object, String field) {
        Set<String> ids = new LinkedHashSet<>();
        JsonNode value = object == null ? null : object.get(field);
        if (value == null || !value.isArray()) {
            return ids;
        }
        for (JsonNode item : value) {
            if (item.isString()) {
                ids.add(item.stringValue());
            }
        }
        return ids;
    }

    private static String textOf(ObjectNode object, String field) {
        JsonNode value = object == null ? null : object.get(field);
        return value != null && value.isString() ? value.stringValue() : null;
    }
}
