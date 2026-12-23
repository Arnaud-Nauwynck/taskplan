package org.taskplan.server.api;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.PriorityQueue;
import java.util.Set;
import java.util.function.Predicate;
import org.taskplan.server.core.ApiExceptions.InvalidException;
import org.taskplan.server.core.PlanPath;
import org.taskplan.server.core.Plans;
import org.taskplan.server.core.Resource;
import org.taskplan.server.operators.ready.DagIndex;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * The context of one task behind {@code GET /plans/{plan}/task/{id}/context} (PRD.md, Context query: outputs of preceding
 * tasks): the outputs of its transitive {@code blockedBy} predecessors, optionally its {@code parent} chain.
 *
 * <p>Predecessors are walked breadth-first over {@code blockedBy}, so {@code depth} is the shortest distance (1 = direct
 * blocker). The graph is read from the ready operator's {@link DagIndex}. That index covers the root plan only, so a
 * predecessor that is not in it (a task of a sub-plan, or one the informer has not delivered yet) is read with a point read
 * from the store, under the same plan visibility. A predecessor that cannot be found at all is listed in {@code pending} with
 * a null title and status (a dangling {@code blockedBy}).
 *
 * <p>Output members: {@code predecessors} (topological order, oldest first among independent tasks), {@code pending} (the
 * predecessors that are not completed, with the dangling ones), {@code files} (the union of the predecessors' output files,
 * each with the ids of the tasks that list it), {@code truncated}, and {@code parents} when requested (nearest first). Any
 * task the token may not GET is left out of every member.
 *
 * <p>{@code maxChars} bounds the total length of the {@code outputSummary} strings of the predecessors and parents. The
 * summaries are cut deepest first, and the oldest first among equal depths, until the total fits.
 */
final class TaskContext {

    /** The resource type of tasks. */
    static final String TASK = DagIndex.TASK_TYPE;

    private static final String ALL = "all";
    private static final String COMPLETED = "completed";
    private static final String UNSTARTED = "unstarted";
    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    /**
     * The parsed query parameters.
     *
     * @param depth the largest distance followed, or {@link #UNLIMITED}
     * @param parents whether the parent chain is included
     * @param completedOnly whether {@code predecessors} lists only completed tasks
     * @param maxChars the bound on the summaries, or null for none
     */
    record Options(int depth, boolean parents, boolean completedOnly, Integer maxChars) {

        /** The depth of {@code depth=all}. */
        static final int UNLIMITED = Integer.MAX_VALUE;

        /**
         * Parses the raw query values; null means absent.
         *
         * @throws InvalidException {@code invalid} (400) for a malformed value
         */
        static Options parse(String depth, String parents, String status, String maxChars) {
            return new Options(
                    parseDepth(depth),
                    parseBoolean("parents", parents, false),
                    parseStatus(status),
                    parseMax(maxChars));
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

        private static boolean parseBoolean(String name, String raw, boolean fallback) {
            if (raw == null) {
                return fallback;
            }
            if ("true".equals(raw)) {
                return true;
            }
            if ("false".equals(raw)) {
                return false;
            }
            throw new InvalidException(name + " must be true or false, got '" + raw + "'");
        }

        private static boolean parseStatus(String raw) {
            if (raw == null || COMPLETED.equals(raw)) {
                return true;
            }
            if (ALL.equals(raw)) {
                return false;
            }
            throw new InvalidException("status must be 'completed' or 'all', got '" + raw + "'");
        }

        private static Integer parseMax(String raw) {
            if (raw == null) {
                return null;
            }
            try {
                int value = Integer.parseInt(raw);
                if (value >= 0) {
                    return value;
                }
            } catch (NumberFormatException notANumber) {
                // reported below
            }
            throw new InvalidException("maxChars must be a non-negative integer, got '" + raw + "'");
        }
    }

    private final Plans plans;
    private final DagIndex index;
    private final Predicate<Resource> admits;

    /**
     * @param plans plan visibility and point reads
     * @param index the ready operator's index, read first
     * @param admits whether the caller may read a task; tasks it refuses are left out
     */
    TaskContext(Plans plans, DagIndex index, Predicate<Resource> admits) {
        this.plans = plans;
        this.index = index;
        this.admits = admits;
    }

    /** A predecessor or parent of the task, with the fields of its entry in the document. */
    private record Entry(Resource resource, int depth, ObjectNode node) {}

    /** The context document of {@code task}, which is read from {@code plan}. */
    ObjectNode document(Resource task, String plan, Options options) {
        Map<String, Resource> found = new HashMap<>();
        Map<String, Integer> depthOf = new HashMap<>();
        List<String> missing = new ArrayList<>();
        walkPredecessors(task, plan, options.depth(), found, depthOf, missing);

        List<String> order = topologicalOrder(found);
        ObjectNode doc = MAPPER.createObjectNode();
        doc.put("task", task.id());
        ArrayNode predecessors = doc.putArray("predecessors");
        ArrayNode pending = doc.putArray("pending");
        List<Entry> entries = new ArrayList<>();
        Map<String, Resource> listed = new LinkedHashMap<>();
        for (String id : order) {
            Resource resource = found.get(id);
            if (!admits.test(resource)) {
                continue;
            }
            String status = statusOf(resource);
            if (!COMPLETED.equals(status)) {
                pending.add(brief(resource, status));
            }
            if (!options.completedOnly() || COMPLETED.equals(status)) {
                Entry entry = entry(resource, depthOf.get(id));
                entries.add(entry);
                predecessors.add(entry.node());
                listed.put(id, resource);
            }
        }
        for (String id : missing) {
            ObjectNode dangling = pending.addObject();
            dangling.put("id", id);
            dangling.putNull("title");
            dangling.putNull("status");
        }

        writeFiles(doc, listed);

        if (options.parents()) {
            ArrayNode parents = doc.putArray("parents");
            for (Entry entry : parentChain(task, plan)) {
                parents.add(entry.node());
                entries.add(entry);
            }
        }
        doc.put("truncated", options.maxChars() != null && truncate(entries, options.maxChars()));
        return doc;
    }

    /** Breadth-first walk over {@code blockedBy}, stopping after {@code limit} levels. */
    private void walkPredecessors(
            Resource task,
            String plan,
            int limit,
            Map<String, Resource> found,
            Map<String, Integer> depthOf,
            List<String> missing) {
        Set<String> seen = new HashSet<>();
        seen.add(task.id());
        List<String> layer = blockersOf(task);
        int depth = 1;
        while (!layer.isEmpty() && depth <= limit) {
            List<String> next = new ArrayList<>();
            for (String id : layer) {
                if (!seen.add(id)) {
                    continue;
                }
                Optional<Resource> resolved = resolve(id, plan);
                if (resolved.isEmpty()) {
                    missing.add(id);
                    continue;
                }
                found.put(id, resolved.get());
                depthOf.put(id, depth);
                next.addAll(blockersOf(resolved.get()));
            }
            layer = next;
            depth++;
        }
    }

    /** The parent chain of {@code task}, nearest first; the chain stops at a missing parent or a loop. */
    private List<Entry> parentChain(Resource task, String plan) {
        List<Entry> chain = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        seen.add(task.id());
        String parentId = textOf(task.body(), "parent");
        int depth = 1;
        while (parentId != null && seen.add(parentId)) {
            Optional<Resource> parent = resolve(parentId, plan);
            if (parent.isEmpty()) {
                break;
            }
            if (admits.test(parent.get())) {
                chain.add(entry(parent.get(), depth));
            }
            parentId = textOf(parent.get().body(), "parent");
            depth++;
        }
        return chain;
    }

    /**
     * The task from the index when it is there and visible from {@code plan}, else the store. Both are the same resource
     * version to within the informer lag.
     */
    private Optional<Resource> resolve(String id, String plan) {
        Optional<Resource> cached = index.task(id)
                .map(DagIndex.TaskNode::resource)
                .filter(resource -> PlanPath.isAncestorOrSelf(resource.plan(), plan));
        return cached.isPresent() ? cached : plans.findVisible(TASK, plan, id);
    }

    /**
     * Kahn's algorithm over the found tasks, releasing the oldest ready task first. A cycle (refused on write, so this is
     * defensive) leaves its tasks at the end in age order.
     */
    private static List<String> topologicalOrder(Map<String, Resource> nodes) {
        Map<String, Integer> indegree = new HashMap<>();
        Map<String, List<String>> dependants = new HashMap<>();
        for (Resource resource : nodes.values()) {
            indegree.put(resource.id(), 0);
        }
        for (Resource resource : nodes.values()) {
            for (String blocker : blockersOf(resource)) {
                if (nodes.containsKey(blocker) && !blocker.equals(resource.id())) {
                    indegree.merge(resource.id(), 1, Integer::sum);
                    dependants
                            .computeIfAbsent(blocker, key -> new ArrayList<>())
                            .add(resource.id());
                }
            }
        }
        Comparator<Resource> byAge = Comparator.comparing(Resource::createdTime).thenComparing(Resource::id);
        PriorityQueue<Resource> ready = new PriorityQueue<>(byAge);
        for (Map.Entry<String, Integer> item : indegree.entrySet()) {
            if (item.getValue() == 0) {
                ready.add(nodes.get(item.getKey()));
            }
        }
        List<String> order = new ArrayList<>();
        Set<String> placed = new HashSet<>();
        while (!ready.isEmpty()) {
            Resource next = ready.poll();
            order.add(next.id());
            placed.add(next.id());
            for (String dependant : dependants.getOrDefault(next.id(), List.of())) {
                if (indegree.merge(dependant, -1, Integer::sum) == 0) {
                    ready.add(nodes.get(dependant));
                }
            }
        }
        nodes.values().stream()
                .filter(resource -> !placed.contains(resource.id()))
                .sorted(byAge)
                .forEach(resource -> order.add(resource.id()));
        return order;
    }

    /** The files of the listed tasks, in order of first appearance, each with the ids of the tasks that output it. */
    private static void writeFiles(ObjectNode doc, Map<String, Resource> listed) {
        Map<String, Set<String>> files = new LinkedHashMap<>();
        for (Resource resource : listed.values()) {
            for (JsonNode path : resource.body().path("outputFiles")) {
                if (path.isString()) {
                    files.computeIfAbsent(path.stringValue(), key -> new LinkedHashSet<>())
                            .add(resource.id());
                }
            }
        }
        ArrayNode out = doc.putArray("files");
        for (Map.Entry<String, Set<String>> file : files.entrySet()) {
            ObjectNode item = out.addObject();
            item.put("path", file.getKey());
            ArrayNode tasks = item.putArray("tasks");
            for (String taskId : file.getValue()) {
                tasks.add(taskId);
            }
        }
    }

    /**
     * Cuts the summaries until their total length is at most {@code maxChars}: deepest first, oldest first among equal
     * depths. Returns whether any summary was cut.
     */
    private static boolean truncate(List<Entry> entries, int maxChars) {
        long total = 0;
        for (Entry entry : entries) {
            total += summaryOf(entry.node()).length();
        }
        long excess = total - maxChars;
        if (excess <= 0) {
            return false;
        }
        List<Entry> cutOrder = new ArrayList<>(entries);
        cutOrder.sort(Comparator.comparingInt(Entry::depth)
                .reversed()
                .thenComparing(entry -> entry.resource().createdTime())
                .thenComparing(entry -> entry.resource().id()));
        for (Entry entry : cutOrder) {
            if (excess <= 0) {
                break;
            }
            String summary = summaryOf(entry.node());
            if (summary.isEmpty()) {
                continue;
            }
            int cut = (int) Math.min(summary.length(), excess);
            excess -= cut;
            int keep = summary.length() - cut;
            if (keep == 0) {
                entry.node().putNull("outputSummary");
            } else {
                entry.node().put("outputSummary", summary.substring(0, keep));
            }
        }
        return true;
    }

    private static String summaryOf(ObjectNode node) {
        JsonNode summary = node.path("outputSummary");
        return summary.isString() ? summary.stringValue() : "";
    }

    private static Entry entry(Resource resource, int depth) {
        JsonNode body = resource.body();
        ObjectNode node = MAPPER.createObjectNode();
        node.put("id", resource.id());
        putText(node, "title", textOf(body, "title"));
        node.put("status", statusOf(resource));
        putText(node, "closeReason", textOf(body, "closeReason"));
        node.put("depth", depth);
        putText(node, "outputSummary", textOf(body, "outputSummary"));
        ArrayNode files = node.putArray("outputFiles");
        for (JsonNode path : body.path("outputFiles")) {
            if (path.isString()) {
                files.add(path.stringValue());
            }
        }
        ArrayNode refs = node.putArray("outputRefs");
        for (JsonNode ref : body.path("outputRefs")) {
            refs.add(ref);
        }
        return new Entry(resource, depth, node);
    }

    private static ObjectNode brief(Resource resource, String status) {
        ObjectNode node = MAPPER.createObjectNode();
        node.put("id", resource.id());
        putText(node, "title", textOf(resource.body(), "title"));
        node.put("status", status);
        return node;
    }

    private static void putText(ObjectNode node, String name, String value) {
        if (value == null) {
            node.putNull(name);
        } else {
            node.put(name, value);
        }
    }

    private static String statusOf(Resource resource) {
        String status = textOf(resource.body(), "status");
        return status == null ? UNSTARTED : status;
    }

    private static List<String> blockersOf(Resource resource) {
        List<String> blockers = new ArrayList<>();
        for (JsonNode item : resource.body().path("blockedBy")) {
            if (item.isString()) {
                blockers.add(item.stringValue());
            }
        }
        return blockers;
    }

    private static String textOf(JsonNode body, String field) {
        JsonNode node = body.path(field);
        return node.isString() ? node.stringValue() : null;
    }
}
