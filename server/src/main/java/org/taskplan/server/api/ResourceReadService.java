package org.taskplan.server.api;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.taskplan.server.core.Aggregation;
import org.taskplan.server.core.ApiExceptions.InvalidException;
import org.taskplan.server.core.ApiExceptions.NotFoundException;
import org.taskplan.server.core.ExpiryReaper;
import org.taskplan.server.core.ListQuery;
import org.taskplan.server.core.ListResult;
import org.taskplan.server.core.PlanPath;
import org.taskplan.server.core.Plans;
import org.taskplan.server.core.Resource;
import org.taskplan.server.core.ResourceKey;
import org.taskplan.server.core.Selectors;
import org.taskplan.server.core.TextSearch;
import org.taskplan.server.core.TypeCatalog;
import org.taskplan.server.core.TypeDefinition;
import org.taskplan.server.security.Authorizer;
import org.taskplan.server.security.Verb;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/** Get, list, subtree list and count of any resource type: authorization, selectors and paging. */
final class ResourceReadService {

    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    /** The query parameters of a list or aggregation, as sent. */
    record ListParams(
            Boolean inherit,
            boolean subtree,
            String labelSelector,
            String fieldSelector,
            String sort,
            String q,
            String include,
            int limit,
            String continueToken,
            String aggregate,
            String groupBy,
            String bucket,
            String timeField,
            String from,
            String to) {}

    /** What a list request answers: a page, or with {@code aggregate} the counts document. */
    sealed interface Listing {}

    record Page(ListResult result) implements Listing {}

    record Counts(ObjectNode document) implements Listing {}

    /** One object; {@code document} is the aggregated task document of an {@code include}, else null. */
    record Found(Resource resource, String document) {}

    private final TypeCatalog types;
    private final Plans plans;
    private final Authorizer authorizer;
    private final ExpiryReaper expiryReaper;

    ResourceReadService(TypeCatalog types, Plans plans, Authorizer authorizer, ExpiryReaper expiryReaper) {
        this.types = types;
        this.plans = plans;
        this.authorizer = authorizer;
        this.expiryReaper = expiryReaper;
    }

    /** {@code id} is the decoded path id of a validated route. */
    Found get(String plan, String type, String id, String include) {
        authorizer.check(type, Verb.GET);
        plans.requireExists(plan);
        // An expired resource is absent here; reap it now rather than at the next sweep, so watchers see DELETED
        // promptly.
        for (String candidate : PlanPath.ancestorsOrSelf(plan)) {
            expiryReaper.reap(new ResourceKey(type, candidate, id));
        }
        Resource found = plans.findVisible(type, plan, id).orElseThrow(() -> notFound(type, plan, id));
        authorizer.checkResource(type, Verb.GET, plan, id, found.body(), true);
        if (include == null) {
            return new Found(found, null);
        }
        if (!TaskShow.TASK.equals(type)) {
            throw new InvalidException("include is only supported for the task type, not '" + type + "'");
        }
        Set<String> includes = TaskShow.parseIncludes(include);
        if (includes.contains("comments") || includes.contains("context")) {
            authorizer.check(TaskShow.COMMENT, Verb.LIST);
        }
        if (includes.contains("lease")) {
            authorizer.check(TaskShow.LEASE, Verb.GET);
        }
        if (includes.contains("dependants")) {
            authorizer.checkList(TaskShow.TASK, plan);
        }
        return new Found(found, MAPPER.writeValueAsString(new TaskShow(plans).document(found, plan, includes)));
    }

    Listing list(String plan, String type, ListParams params) {
        TypeDefinition definition = QueryRules.definitionFor(types, plan, type);
        authorizer.checkList(type, plan);
        boolean subtree = params.subtree();
        boolean inherit = QueryRules.inheritFor(params.inherit(), subtree);
        if (params.aggregate() != null) {
            return new Counts(aggregated(plan, type, definition, inherit, params));
        }
        if (params.groupBy() != null
                || params.bucket() != null
                || params.timeField() != null
                || params.from() != null
                || params.to() != null) {
            throw new InvalidException("groupBy, bucket, timeField, from and to need aggregate=count");
        }
        checkLimit(params.limit());
        Selectors.FieldSelector fields = Selectors.FieldSelector.parse(params.fieldSelector());
        List<Selectors.SortKey> keys = Selectors.SortKey.parse(params.sort());
        fields = QueryRules.checkDeclared(definition, fields, keys);
        TextSearch text = textCondition(plan, type, definition, inherit, params);
        ListQuery query = new ListQuery(
                type,
                null,
                false,
                Selectors.LabelSelector.parse(params.labelSelector()),
                fields,
                keys,
                params.limit(),
                params.continueToken(),
                text);
        return new Page(select(query, plan, inherit, subtree));
    }

    /** A page over {@code plan} and all its sub-plans, without full-text condition or aggregation. */
    ListResult listSubtree(
            String plan, String type, String labelSelector, String fieldSelector, int limit, String continueToken) {
        TypeDefinition definition = QueryRules.definitionFor(types, plan, type);
        authorizer.checkList(type, plan);
        checkLimit(limit);
        Selectors.FieldSelector fields = Selectors.FieldSelector.parse(fieldSelector);
        fields = QueryRules.checkDeclared(definition, fields, List.of());
        return plans.listSubtree(
                new ListQuery(
                        type,
                        null,
                        false,
                        Selectors.LabelSelector.parse(labelSelector),
                        fields,
                        List.of(),
                        limit,
                        continueToken),
                plan);
    }

    private static void checkLimit(int limit) {
        if (limit < 1 || limit > QueryRules.MAX_PAGE_SIZE) {
            throw new InvalidException("limit must be between 1 and " + QueryRules.MAX_PAGE_SIZE + ", got " + limit);
        }
    }

    /** The objects of a list: of {@code plan} and all its sub-plans with {@code subtree}, else as inherited or not. */
    private ListResult select(ListQuery query, String plan, boolean inherit, boolean subtree) {
        return subtree ? plans.listSubtree(query, plan) : plans.list(query, plan, inherit);
    }

    /**
     * Counts the resources matching the selectors, {@code q} and {@code include} (the same selection as a list) by
     * {@code groupBy} fields and, with {@code bucket}, by a UTC time bucket of {@code timeField} within {@code from} (inclusive)
     * and {@code to} (exclusive). Only {@code aggregate=count} exists in v1. The response carries the list revision as
     * {@code version}; without a bucket it is {@code groups: [{key, count}]}, with one {@code buckets: [{groupBy, time,
     * count}]}. Paging parameters do not apply.
     */
    private ObjectNode aggregated(
            String plan, String type, TypeDefinition definition, boolean inherit, ListParams params) {
        if (!"count".equals(params.aggregate())) {
            throw new InvalidException("aggregate must be count (the only aggregate in v1), got " + params.aggregate());
        }
        if (params.sort() != null || params.continueToken() != null) {
            throw new InvalidException("aggregate does not take sort or continue");
        }
        Aggregation.Request request = Aggregation.Request.parse(
                params.groupBy(), params.bucket(), params.timeField(), params.from(), params.to());
        Selectors.FieldSelector fields = Selectors.FieldSelector.parse(params.fieldSelector());
        // groupBy follows the sort rules: system fields or declared indexed fields, not list paths.
        fields = QueryRules.checkDeclared(
                definition,
                fields,
                request.groupBy().stream()
                        .map(path -> new Selectors.SortKey(path, false))
                        .toList());
        TextSearch text = textCondition(plan, type, definition, inherit, params);
        ListResult all = select(
                new ListQuery(
                        type,
                        null,
                        false,
                        Selectors.LabelSelector.parse(params.labelSelector()),
                        fields,
                        List.of(),
                        0,
                        null,
                        text),
                plan,
                inherit,
                params.subtree());
        Aggregation.Result result = Aggregation.count(request, all.items());
        ObjectNode root = MAPPER.createObjectNode();
        root.put("version", all.revision());
        if (request.bucket() == null) {
            ArrayNode groups = root.putArray("groups");
            for (Aggregation.Count count : result.counts()) {
                ObjectNode group = groups.addObject();
                group.set("key", groupKey(count.groupBy()));
                group.put("count", count.count());
            }
        } else {
            ArrayNode buckets = root.putArray("buckets");
            for (Aggregation.Count count : result.counts()) {
                ObjectNode bucket = buckets.addObject();
                bucket.set("groupBy", groupKey(count.groupBy()));
                bucket.put("time", count.time());
                bucket.put("count", count.count());
            }
        }
        return root;
    }

    private static ObjectNode groupKey(Map<String, JsonNode> values) {
        ObjectNode key = MAPPER.createObjectNode();
        for (Map.Entry<String, JsonNode> entry : values.entrySet()) {
            if (entry.getValue() == null) {
                key.putNull(entry.getKey());
            } else {
                key.set(entry.getKey(), entry.getValue());
            }
        }
        return key;
    }

    /**
     * The full-text condition of a list or aggregation: {@code q} over the type's text fields, widened to the comments of a
     * task with {@code include=comments}.
     */
    private TextSearch textCondition(
            String plan, String type, TypeDefinition definition, boolean inherit, ListParams params) {
        String include = params.include();
        TextSearch text = TextSearch.parse(params.q(), definition.textFields());
        if (include != null && !include.isBlank()) {
            if (!TaskShow.TASK.equals(type) || !"comments".equals(include.strip())) {
                throw new InvalidException("include on a list accepts only 'comments', and only for type 'task'");
            }
            if (!text.isNone()) {
                text = text.withRelatedTokens(commentTokens(plan, inherit, params.subtree()));
            }
        }
        return text;
    }

    /**
     * The tokens of the comments in the scope of the list (see {@link #select}), grouped by the task they belong to, keyed
     * {@code plan/task-id} (a comment matches only a task of its own plan). Used by {@code q} with
     * {@code include=comments}.
     */
    private Map<String, Set<String>> commentTokens(String plan, boolean inherit, boolean subtree) {
        authorizer.check(TaskShow.COMMENT, Verb.LIST);
        List<String> fields = types.get(TaskShow.COMMENT).textFields();
        Map<String, Set<String>> byTask = new HashMap<>();
        String token = null;
        do {
            ListResult page = select(
                    new ListQuery(
                            TaskShow.COMMENT,
                            null,
                            false,
                            null,
                            null,
                            ListQuery.DEFAULT_SORT,
                            QueryRules.MAX_PAGE_SIZE,
                            token),
                    plan,
                    inherit,
                    subtree);
            for (Resource comment : page.items()) {
                String task = comment.body().path("task").asString("");
                if (!task.isEmpty()) {
                    byTask.computeIfAbsent(comment.plan() + "/" + task, k -> new HashSet<>())
                            .addAll(TextSearch.tokensOf(comment, fields));
                }
            }
            token = page.continueToken();
        } while (token != null);
        return byTask;
    }

    private static NotFoundException notFound(String type, String plan, String id) {
        return new NotFoundException(
                "resource not found: " + type + "/" + plan + "/" + id, type + "/" + plan + "/" + id);
    }
}
