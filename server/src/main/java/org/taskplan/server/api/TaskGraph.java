package org.taskplan.server.api;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Predicate;
import org.taskplan.server.core.ApiExceptions.InvalidException;
import org.taskplan.server.core.PlanPath;
import org.taskplan.server.core.Resource;
import org.taskplan.server.operators.ready.DagIndex;
import org.taskplan.server.operators.ready.DagIndex.TaskNode;
import org.taskplan.server.operators.ready.ReadyRules;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * The graph document behind {@code GET /plans/{plan}/graph} (PRD.md, UI: DAG view; MCP {@code get_graph}): nodes and edges of
 * a plan subtree, or of the neighbourhood of one task.
 *
 * <p>Scope: the tasks of the addressed plan and of its descendants form the container. A task of an ancestor plan is in scope
 * as well, since a task may be blocked by one of its ancestors' tasks (predecessors are in the same plan or an ancestor).
 * Sibling and unrelated plans are never in scope.
 *
 * <p>Without a root, the nodes are every in-scope task of the plan subtree. With a {@code root} task, the graph is a breadth-first
 * walk from it, over the edges selected by {@code direction}: {@code up} follows {@code blockedBy} (predecessors) and
 * {@code parent} (ancestors); {@code down} follows the dependants and the children; {@code both} follows all of them. The walk
 * stops after {@code depth} levels (1 = the direct neighbours). The root is always a node; closed tasks ({@code completed} or
 * {@code canceled}) are left out unless {@code include=closed}, and a left-out task is not walked through.
 *
 * <p>Edges are induced: every edge between two nodes of the document is listed. {@code blocks} goes from a blocker to the task
 * that lists it in {@code blockedBy}; {@code parent} goes from a parent to its child. The {@code relates} kind of the PRD is not
 * produced, since the task type has no relation field (PRD-technical, Relations).
 *
 * <p>The graph is read from the ready operator's {@link DagIndex}, so it is eventually consistent with the store. At most
 * {@link #MAX_NODES} nodes are returned; {@code truncated} tells when the graph was cut. Nodes the caller may not read are left
 * out of every member, as in the context query.
 */
final class TaskGraph {

    /** The node cap of a response. */
    static final int MAX_NODES = 2000;

    /** The resource type of tasks. */
    static final String TASK = DagIndex.TASK_TYPE;

    private static final JsonMapper MAPPER = JsonMapper.builder().build();
    private static final String ALL = "all";
    private static final String CLOSED = "closed";

    /** Which edges a walk from the root follows. */
    enum Direction {
        UP,
        DOWN,
        BOTH;

        /**
         * Parses the {@code direction} parameter; null means {@code both}.
         *
         * @throws InvalidException {@code invalid} (400) for any other value
         */
        static Direction parse(String raw) {
            if (raw == null) {
                return BOTH;
            }
            return switch (raw.toLowerCase(Locale.ROOT)) {
                case "up" -> UP;
                case "down" -> DOWN;
                case "both" -> BOTH;
                default -> throw new InvalidException("direction must be up, down or both, got '" + raw + "'");
            };
        }
    }

    /**
     * The parsed query parameters.
     *
     * @param depth the largest number of levels walked from the root, or {@link #UNLIMITED}
     * @param direction the edges a walk follows
     * @param includeClosed whether closed tasks are listed
     */
    record Options(int depth, Direction direction, boolean includeClosed) {

        /** The depth of {@code depth=all}. */
        static final int UNLIMITED = Integer.MAX_VALUE;

        /**
         * Parses the raw query values; null means absent.
         *
         * @throws InvalidException {@code invalid} (400) for a malformed value
         */
        static Options parse(String depth, String direction, String include) {
            return new Options(parseDepth(depth), Direction.parse(direction), parseInclude(include));
        }

        private static int parseDepth(String raw) {
            if (raw == null || ALL.equals(raw)) {
                return UNLIMITED;
            }
            try {
                int value = Integer.parseInt(raw);
                if (value >= 1) {
                    return value;
                }
            } catch (NumberFormatException notANumber) {
                // reported below
            }
            throw new InvalidException("depth must be 'all' or a positive integer, got '" + raw + "'");
        }

        private static boolean parseInclude(String raw) {
            if (raw == null) {
                return false;
            }
            if (CLOSED.equals(raw)) {
                return true;
            }
            throw new InvalidException("include must be 'closed' when given, got '" + raw + "'");
        }
    }

    private final DagIndex index;
    private final Predicate<Resource> admits;
    private final Instant now;
    private final int maxNodes;

    /**
     * @param index the ready operator's index
     * @param admits whether the caller may read a task; tasks it refuses are left out
     * @param now the time used for the ready and claimed members
     * @param maxNodes the node cap
     */
    TaskGraph(DagIndex index, Predicate<Resource> admits, Instant now, int maxNodes) {
        this.index = index;
        this.admits = admits;
        this.now = now;
        this.maxNodes = maxNodes;
    }

    /** Whether a task of {@code taskPlan} is in the scope of {@code plan}: same plan, a descendant or an ancestor. */
    static boolean inScope(String taskPlan, String plan) {
        return PlanPath.isAncestorOrSelf(taskPlan, plan) || PlanPath.isAncestorOrSelf(plan, taskPlan);
    }

    /**
     * The graph document of {@code plan}.
     *
     * @param plan the addressed plan (already checked to exist)
     * @param root the root task, already resolved and in scope, or null for the whole plan subtree
     * @param options the parsed parameters
     */
    ObjectNode document(String plan, TaskNode root, Options options) {
        Map<String, TaskNode> nodes = new LinkedHashMap<>();
        boolean truncated;
        if (root == null) {
            truncated = subtree(plan, options, nodes);
        } else {
            nodes.put(root.id(), root);
            truncated = walk(plan, root, options, nodes);
        }
        return render(plan, root, nodes, truncated);
    }

    /** Every accepted task of the plan subtree, oldest first; returns whether the cap cut the list. */
    private boolean subtree(String plan, Options options, Map<String, TaskNode> nodes) {
        List<TaskNode> candidates = new ArrayList<>();
        for (TaskNode node : index.tasks()) {
            Resource resource = node.resource();
            if (PlanPath.isAncestorOrSelf(plan, resource.plan()) && accept(node, plan, options)) {
                candidates.add(node);
            }
        }
        candidates.sort(Comparator.comparing((TaskNode node) -> node.resource().createdTime())
                .thenComparing(node -> node.id()));
        for (TaskNode node : candidates) {
            if (nodes.size() >= maxNodes) {
                return true;
            }
            nodes.put(node.id(), node);
        }
        return false;
    }

    /** Breadth-first walk from {@code root}; returns whether the cap cut the walk. */
    private boolean walk(String plan, TaskNode root, Options options, Map<String, TaskNode> nodes) {
        Set<String> considered = new HashSet<>();
        considered.add(root.id());
        List<TaskNode> frontier = List.of(root);
        int level = 0;
        while (!frontier.isEmpty() && level < options.depth()) {
            List<TaskNode> next = new ArrayList<>();
            for (TaskNode node : frontier) {
                for (String neighbourId : neighbours(node, options.direction())) {
                    if (!considered.add(neighbourId)) {
                        continue;
                    }
                    Optional<TaskNode> found = index.task(neighbourId);
                    if (found.isEmpty() || !accept(found.get(), plan, options)) {
                        continue;
                    }
                    if (nodes.size() >= maxNodes) {
                        return true;
                    }
                    nodes.put(neighbourId, found.get());
                    next.add(found.get());
                }
            }
            frontier = next;
            level++;
        }
        return false;
    }

    /** The ids adjacent to {@code node} along the selected edges, sorted so that the walk is deterministic. */
    private Set<String> neighbours(TaskNode node, Direction direction) {
        Set<String> ids = new TreeSet<>();
        if (direction != Direction.DOWN) {
            ids.addAll(node.blockedBy());
            if (node.parent() != null) {
                ids.add(node.parent());
            }
        }
        if (direction != Direction.UP) {
            ids.addAll(index.dependants(node.id()));
            ids.addAll(index.children(node.id()));
        }
        ids.remove(node.id());
        return ids;
    }

    /** Whether a non-root task is listed: in scope, readable by the caller, and open unless closed tasks are requested. */
    private boolean accept(TaskNode node, String plan, Options options) {
        Resource resource = node.resource();
        if (!inScope(resource.plan(), plan) || !admits.test(resource)) {
            return false;
        }
        return options.includeClosed() || !isClosed(node.status());
    }

    private static boolean isClosed(String status) {
        return "completed".equals(status) || "canceled".equals(status);
    }

    private ObjectNode render(String plan, TaskNode root, Map<String, TaskNode> nodes, boolean truncated) {
        ObjectNode doc = MAPPER.createObjectNode();
        doc.put("plan", plan);
        if (root == null) {
            doc.putNull("root");
        } else {
            doc.put("root", root.id());
        }
        ArrayNode out = doc.putArray("nodes");
        for (TaskNode node : nodes.values()) {
            out.add(renderNode(node));
        }
        ArrayNode edges = doc.putArray("edges");
        for (TaskNode node : nodes.values()) {
            for (String blocker : node.blockedBy()) {
                if (nodes.containsKey(blocker) && !blocker.equals(node.id())) {
                    edge(edges, blocker, node.id(), "blocks");
                }
            }
            if (node.parent() != null
                    && nodes.containsKey(node.parent())
                    && !node.parent().equals(node.id())) {
                edge(edges, node.parent(), node.id(), "parent");
            }
        }
        doc.put("truncated", truncated);
        return doc;
    }

    private ObjectNode renderNode(TaskNode node) {
        Resource resource = node.resource();
        JsonNode body = resource.body();
        ObjectNode out = MAPPER.createObjectNode();
        out.put("id", node.id());
        out.put("plan", resource.plan());
        out.set("title", body.get("title"));
        out.put("status", node.status());
        out.set("priority", body.get("priority"));
        out.set("kind", body.get("kind"));
        out.put("ready", ReadyRules.evaluate(node, index, now).ready());
        out.set("claimed", claimed(node.id()));
        return out;
    }

    /** The live claim of the task ({@code holder}, {@code expireTime}), or null when it has none. */
    private ObjectNode claimed(String taskId) {
        Optional<Resource> lease = index.lease(taskId).filter(live -> !live.isExpired(now));
        if (lease.isEmpty()) {
            return null;
        }
        ObjectNode claim = MAPPER.createObjectNode();
        JsonNode holder = lease.get().body().get("holder");
        claim.set("holder", holder);
        claim.put(
                "expireTime",
                lease.get().expireTime() == null
                        ? null
                        : lease.get().expireTime().toString());
        return claim;
    }

    private static void edge(ArrayNode edges, String from, String to, String kind) {
        ObjectNode item = edges.addObject();
        item.put("from", from);
        item.put("to", to);
        item.put("kind", kind);
    }
}
