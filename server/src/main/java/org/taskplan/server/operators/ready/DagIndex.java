package org.taskplan.server.operators.ready;

import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.taskplan.server.core.Resource;
import tools.jackson.databind.JsonNode;

/**
 * In-memory index of the task graph and of the task leases (PRD-technical.md, Operators and runner: the ready-label operator
 * builds its DAG from the task cache). It holds, per task id, the fields the ready computation reads, the reverse
 * {@code blockedBy} edges (blocker id to dependants), and the live-or-expired leases of tasks by task id, since a task's
 * claim lease has the task's id.
 *
 * <p>Task ids are day-based and unique across the server (PRD.md, Id scheme), so the index is keyed by id alone. The index
 * is fed from informers: a change is applied with {@link #putTask}, {@link #removeTask}, {@link #putLease} and
 * {@link #removeLease}. All methods are synchronized, so reads from reconcile workers see a consistent state per call.
 */
public final class DagIndex {

    /** The resource type of tasks. */
    public static final String TASK_TYPE = "task";

    /** The resource type of leases. */
    public static final String LEASE_TYPE = "lease";

    /** The {@code notBefore} of a task whose stored value cannot be read: a time that never passes. */
    static final Instant NEVER = Instant.MAX;

    private static final Logger LOG = LoggerFactory.getLogger(DagIndex.class);

    /**
     * The fields of a task the ready computation reads, read once when the task changes.
     *
     * @param resource the task as stored
     * @param status the status, {@code unstarted} when absent
     * @param closeReason the close reason, or null
     * @param blockedBy the ids listed in {@code blockedBy}, in order
     * @param notBefore the {@code notBefore} time, or null; {@link #NEVER} when the stored value is not a time
     * @param parent the {@code parent} id, or null
     */
    public record TaskNode(
            Resource resource,
            String status,
            String closeReason,
            List<String> blockedBy,
            Instant notBefore,
            String parent) {

        /** The task id. */
        public String id() {
            return resource.id();
        }
    }

    private final Map<String, TaskNode> tasks = new HashMap<>();
    private final Map<String, Set<String>> dependants = new HashMap<>();
    private final Map<String, Set<String>> children = new HashMap<>();
    private final Map<String, Resource> leases = new HashMap<>();

    /** Adds or replaces a task and its {@code blockedBy} and {@code parent} edges. */
    public synchronized void putTask(Resource task) {
        TaskNode old = tasks.get(task.id());
        if (old != null) {
            unlinkEdges(old);
        }
        TaskNode node = toNode(task);
        tasks.put(task.id(), node);
        for (String blocker : node.blockedBy()) {
            dependants.computeIfAbsent(blocker, id -> new HashSet<>()).add(task.id());
        }
        if (node.parent() != null) {
            children.computeIfAbsent(node.parent(), id -> new HashSet<>()).add(task.id());
        }
    }

    /**
     * Removes a task and its outgoing edges. Its incoming edges (dependants and children) stay, so the tasks that reference
     * it are still found.
     */
    public synchronized void removeTask(String id) {
        TaskNode old = tasks.remove(id);
        if (old != null) {
            unlinkEdges(old);
        }
    }

    /** The task with this id, when present. */
    public synchronized Optional<TaskNode> task(String id) {
        return Optional.ofNullable(tasks.get(id));
    }

    /** The {@code parent} of the task with this id, when the task is present and has one. */
    public synchronized Optional<String> parent(String id) {
        TaskNode node = tasks.get(id);
        if (node == null) {
            return Optional.empty();
        }
        return Optional.ofNullable(text(node.resource().body().path("parent")));
    }

    /** The ids of the tasks that list {@code id} in their {@code blockedBy}, present or not. */
    public synchronized Set<String> dependants(String id) {
        return Set.copyOf(dependants.getOrDefault(id, Set.of()));
    }

    /** The ids of the tasks whose {@code parent} is {@code id}, present or not. */
    public synchronized Set<String> children(String id) {
        return Set.copyOf(children.getOrDefault(id, Set.of()));
    }

    /** Adds or replaces a lease. Only leases of resource type {@code task} are kept. */
    public synchronized void putLease(Resource lease) {
        if (TASK_TYPE.equals(resourceType(lease))) {
            leases.put(lease.id(), lease);
        }
    }

    /** Removes a lease. Only leases of resource type {@code task} are kept. */
    public synchronized void removeLease(Resource lease) {
        if (TASK_TYPE.equals(resourceType(lease))) {
            leases.remove(lease.id());
        }
    }

    /**
     * The live lease of the task with this id: present and not expired at {@code now}. The index keeps expired leases
     * until the reaper deletes them.
     */
    public synchronized Optional<Resource> liveLease(String taskId, Instant now) {
        return Optional.ofNullable(leases.get(taskId)).filter(lease -> !lease.isExpired(now));
    }

    /** A snapshot of every task in the index. */
    public synchronized Collection<TaskNode> tasks() {
        return List.copyOf(tasks.values());
    }

    /** The number of tasks in the index. */
    public synchronized int taskCount() {
        return tasks.size();
    }

    private void unlinkEdges(TaskNode node) {
        for (String blocker : node.blockedBy()) {
            unlink(dependants, blocker, node.id());
        }
        if (node.parent() != null) {
            unlink(children, node.parent(), node.id());
        }
    }

    private static void unlink(Map<String, Set<String>> edges, String from, String to) {
        Set<String> set = edges.get(from);
        if (set != null) {
            set.remove(to);
            if (set.isEmpty()) {
                edges.remove(from);
            }
        }
    }

    /** The node of a task as the index stores it, for a task read from the store that the index does not hold yet. */
    public static TaskNode toNode(Resource task) {
        var body = task.body();
        String status = text(body.path("status"));
        String closeReason = text(body.path("closeReason"));
        List<String> blockedBy = new ArrayList<>();
        for (JsonNode item : body.path("blockedBy")) {
            String id = text(item);
            if (id != null) {
                blockedBy.add(id);
            }
        }
        return new TaskNode(
                task,
                status == null ? "unstarted" : status,
                closeReason,
                List.copyOf(blockedBy),
                notBefore(task),
                text(body.path("parent")));
    }

    /** A value stored before writes checked it must not fail the readers: the task is then not ready. */
    private static Instant notBefore(Resource task) {
        String value = text(task.body().path("notBefore"));
        if (value == null) {
            return null;
        }
        try {
            return Instant.parse(value);
        } catch (DateTimeParseException e) {
            LOG.warn("task {} is not ready: its notBefore is not a time: {}", task.id(), value);
            return NEVER;
        }
    }

    /** The string value of {@code node}, or null when it is missing or not a string. */
    static String text(JsonNode node) {
        return node.isString() ? node.stringValue() : null;
    }

    private static String resourceType(Resource lease) {
        return text(lease.body().path("resourceType"));
    }
}
