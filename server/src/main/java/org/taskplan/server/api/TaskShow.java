package org.taskplan.server.api;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import org.taskplan.server.core.ApiExceptions.InvalidException;
import org.taskplan.server.core.ListQuery;
import org.taskplan.server.core.ListResult;
import org.taskplan.server.core.Plans;
import org.taskplan.server.core.Resource;
import org.taskplan.server.core.ResourceCodec;
import org.taskplan.server.core.Selectors;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * The aggregated view of one task behind {@code GET /plans/{plan}/task/{id}?include=...} (PRD.md, {@code taskplan show}).
 *
 * <p>The document is {@code {"task": {...}}} plus one member per requested include, read in the same request:
 *
 * <ul>
 *   <li>{@code comments}: the task's comments ({@code kind} comment), in time order;
 *   <li>{@code context}: the appended context of the task ({@code kind} context), in time order;
 *   <li>{@code lease}: the current claim ({@code holder}, {@code expireTime}) or {@code null};
 *   <li>{@code blockers}: the tasks in the task's {@code blockedBy}, as {@code {id, title, status}}; a blocker that does not
 *       exist (dangling) has {@code null} title and status;
 *   <li>{@code dependants}: the visible tasks whose {@code blockedBy} names this task, as {@code {id, title, status}}.
 * </ul>
 *
 * <p>Only the requested members are present. The lookups follow plan visibility from the addressed plan (its own objects
 * and its ancestors'), so a dependant living in a sub-plan is not listed.
 */
final class TaskShow {

    /** The include names accepted by {@code ?include=}. */
    static final Set<String> INCLUDES = Set.of("comments", "context", "lease", "blockers", "dependants");

    static final String TASK = "task";
    static final String COMMENT = "comment";
    static final String LEASE = "lease";

    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    private final Plans plans;

    TaskShow(Plans plans) {
        this.plans = plans;
    }

    /**
     * Parses an {@code include} value: comma-separated names. {@code deps} stands for both {@code blockers} and
     * {@code dependants}.
     *
     * @throws InvalidException {@code invalid} (400) for an empty list or an unknown name
     */
    static Set<String> parseIncludes(String value) {
        Set<String> names = new LinkedHashSet<>();
        for (String raw : value.split(",")) {
            String name = raw.strip().toLowerCase(Locale.ROOT);
            if (name.isEmpty()) {
                throw new InvalidException("include must name at least one of " + INCLUDES + " (or deps)");
            }
            if (name.equals("deps")) {
                names.add("blockers");
                names.add("dependants");
            } else if (INCLUDES.contains(name)) {
                names.add(name);
            } else {
                throw new InvalidException(
                        "unknown include '" + raw.strip() + "': expected one of " + INCLUDES + " or deps");
            }
        }
        return names;
    }

    /** The document for {@code task} (already read from {@code plan}) with the requested {@code includes}. */
    ObjectNode document(Resource task, String plan, Set<String> includes) {
        ObjectNode out = ResourceCodec.toNode(task);
        ObjectNode doc = MAPPER.createObjectNode();
        doc.set(TASK, out);
        String id = task.id();
        if (includes.contains("comments") || includes.contains("context")) {
            List<JsonNode> comments = new ArrayList<>();
            List<JsonNode> context = new ArrayList<>();
            for (Resource comment : all(COMMENT, plan, Selectors.LabelSelector.parse("task=" + id), null)) {
                String kind = comment.body().path("kind").asString("comment");
                (kind.equals("context") ? context : comments).add(ResourceCodec.toNode(comment));
            }
            if (includes.contains("comments")) {
                doc.set("comments", array(comments));
            }
            if (includes.contains("context")) {
                doc.set("context", array(context));
            }
        }
        if (includes.contains("lease")) {
            doc.set("lease", lease(id, plan));
        }
        if (includes.contains("blockers")) {
            ArrayNode blockers = doc.putArray("blockers");
            JsonNode blockedBy = task.body().path("blockedBy");
            for (JsonNode blocker : blockedBy) {
                blockers.add(summary(blocker.asString(), plan));
            }
        }
        if (includes.contains("dependants")) {
            ArrayNode dependants = doc.putArray("dependants");
            Selectors.FieldSelector byBlocker = Selectors.FieldSelector.parse("blockedBy=" + id);
            for (Resource dependant : all(TASK, plan, null, byBlocker)) {
                dependants.add(summary(dependant));
            }
        }
        return doc;
    }

    private ObjectNode lease(String id, String plan) {
        Optional<Resource> lease = plans.findVisible(LEASE, plan, id);
        if (lease.isEmpty()) {
            return null;
        }
        ObjectNode node = MAPPER.createObjectNode();
        JsonNode holder = lease.get().body().path("holder");
        node.set("holder", holder.isMissingNode() ? null : holder);
        node.put(
                "expireTime",
                lease.get().expireTime() == null
                        ? null
                        : lease.get().expireTime().toString());
        return node;
    }

    private ObjectNode summary(String id, String plan) {
        Optional<Resource> found = plans.findVisible(TASK, plan, id);
        if (found.isEmpty()) {
            ObjectNode node = MAPPER.createObjectNode();
            node.put("id", id);
            node.putNull("title");
            node.putNull("status");
            return node;
        }
        return summary(found.get());
    }

    private static ObjectNode summary(Resource task) {
        ObjectNode node = MAPPER.createObjectNode();
        node.put("id", task.id());
        node.set("title", task.body().get("title"));
        node.set("status", task.body().get("status"));
        return node;
    }

    /** Every page of the visible objects of {@code type} matching the selectors, in the default time order. */
    private List<Resource> all(
            String type, String plan, Selectors.LabelSelector labels, Selectors.FieldSelector fields) {
        List<Resource> out = new ArrayList<>();
        String token = null;
        do {
            ListResult page = plans.list(
                    new ListQuery(type, null, false, labels, fields, ListQuery.DEFAULT_SORT, 500, token), plan, true);
            out.addAll(page.items());
            token = page.continueToken();
        } while (token != null);
        return out;
    }

    private static ArrayNode array(List<JsonNode> items) {
        ArrayNode array = MAPPER.createArrayNode();
        items.forEach(array::add);
        return array;
    }
}
