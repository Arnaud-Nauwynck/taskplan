package org.taskplan.server.store.file;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;
import java.util.Set;
import java.util.TreeMap;
import org.taskplan.server.core.ListQuery;
import org.taskplan.server.core.PlanPath;
import org.taskplan.server.core.Resource;
import org.taskplan.server.core.ResourceKey;
import org.taskplan.server.core.Selectors;
import org.taskplan.server.core.Selectors.FieldOp;
import org.taskplan.server.core.Selectors.FieldRequirement;
import org.taskplan.server.core.Selectors.LabelOp;
import org.taskplan.server.core.Selectors.LabelRequirement;
import org.taskplan.server.core.TypeDefinition;
import org.taskplan.server.core.TypeDefinition.Reference;
import tools.jackson.databind.JsonNode;

/**
 * In-memory indexes of the file backend (PRD-technical.md: "by key, by label, by plan ancestry, reverse blockedBy"):
 *
 * <ul>
 *   <li>by type, and by (type, plan) with the plans sorted, so a plan and its sub-plans are one or two ranges;
 *   <li>labels: type, label key, value to keys, the inverted index behind label selectors;
 *   <li>the declared {@code indexedFields} of each type: exact text and sorted text and numbers, for field selectors. An
 *       array field indexes each element, since a field selector matches when one element does;
 *   <li>the declared {@code references} of each type, reversed: target id to the resources that hold it.
 * </ul>
 *
 * <p>The indexes only narrow a list to candidates. {@link #candidates} returns a superset of the matches, and the exact
 * filter in {@code StoreSupport.page} decides every match, so an index can cost time but never change a result. Every
 * change of the state is applied here under the store's lock, and replay at startup applies the same changes.
 *
 * <p>Not thread-safe: the owning store calls it under its lock.
 */
final class ResourceIndex {

    /** Exact text and sorted values of one declared field. */
    private static final class FieldIndex {
        /** Text of every value: a string as is, anything else as its JSON text, which is what equality compares. */
        final TreeMap<String, Set<ResourceKey>> texts = new TreeMap<>();
        /** Numeric values, for numeric ranges. */
        final TreeMap<BigDecimal, Set<ResourceKey>> numbers = new TreeMap<>();
    }

    /** The sets a list is answered from, and their total size. */
    private record Choice(List<Set<ResourceKey>> sets, long size) {

        static Choice of(List<Set<ResourceKey>> sets) {
            long size = 0;
            for (Set<ResourceKey> set : sets) {
                size += set.size();
            }
            return new Choice(sets, size);
        }

        Collection<ResourceKey> union() {
            if (sets.size() == 1) {
                return sets.getFirst();
            }
            Set<ResourceKey> all = new HashSet<>();
            sets.forEach(all::addAll);
            return all;
        }
    }

    private final Map<String, Set<ResourceKey>> byType = new HashMap<>();
    private final Map<String, TreeMap<String, Set<ResourceKey>>> byPlan = new HashMap<>();
    private final Map<String, Map<String, Set<ResourceKey>>> byId = new HashMap<>();
    private final Map<String, Map<String, Map<String, Set<ResourceKey>>>> labels = new HashMap<>();
    private final Map<String, Map<String, FieldIndex>> fields = new HashMap<>();
    private final Map<String, Map<String, Map<String, Set<ResourceKey>>>> referrers = new HashMap<>();

    /** Indexes a stored resource. */
    void add(Resource resource) {
        update(resource, true);
    }

    /** Removes a resource that is no longer stored; {@code resource} must be the version that was added. */
    void remove(Resource resource) {
        update(resource, false);
    }

    private void update(Resource resource, boolean add) {
        ResourceKey key = ResourceKey.of(resource);
        String type = key.type();
        if (add) {
            put(byType, type, key);
            put(byPlan.computeIfAbsent(type, t -> new TreeMap<>()), key.plan(), key);
            put(byId.computeIfAbsent(type, t -> new HashMap<>()), key.id(), key);
        } else {
            drop(byType, type, key);
            drop(byPlan.get(type), key.plan(), key);
            drop(byId.get(type), key.id(), key);
        }
        Map<String, Map<String, Set<ResourceKey>>> typeLabels = labels.computeIfAbsent(type, t -> new HashMap<>());
        for (Map.Entry<String, String> label : resource.labels().entrySet()) {
            Map<String, Set<ResourceKey>> values = typeLabels.computeIfAbsent(label.getKey(), k -> new HashMap<>());
            if (add) {
                put(values, label.getValue(), key);
            } else {
                drop(values, label.getValue(), key);
            }
        }
        updateDeclared(resource, add);
    }

    /** Updates only the declared field and reference indexes of the resource's type. */
    private void updateDeclared(Resource resource, boolean add) {
        ResourceKey key = ResourceKey.of(resource);
        Map<String, FieldIndex> declaredFields = fields.get(key.type());
        if (declaredFields != null) {
            for (Map.Entry<String, FieldIndex> field : declaredFields.entrySet()) {
                indexValues(field.getValue(), Selectors.fieldValue(resource, field.getKey()), key, add);
            }
        }
        Map<String, Map<String, Set<ResourceKey>>> declaredRefs = referrers.get(key.type());
        if (declaredRefs != null) {
            for (Map.Entry<String, Map<String, Set<ResourceKey>>> reference : declaredRefs.entrySet()) {
                for (String target : referenceTargets(Selectors.fieldValue(resource, reference.getKey()))) {
                    if (add) {
                        put(reference.getValue(), target, key);
                    } else {
                        drop(reference.getValue(), target, key);
                    }
                }
            }
        }
    }

    /**
     * Declares the indexed fields and references of {@code definition} and builds them from {@code resources}, replacing
     * any earlier declaration of the type. Resources of other types in the collection are skipped.
     */
    void declare(TypeDefinition definition, Collection<Resource> resources) {
        String type = definition.name();
        Map<String, FieldIndex> declaredFields = new HashMap<>();
        for (String path : definition.indexedFields()) {
            String body = path.endsWith("[]") ? path.substring(0, path.length() - 2) : path;
            if (!Selectors.systemFields().contains(body)) {
                declaredFields.put(body, new FieldIndex());
            }
        }
        Map<String, Map<String, Set<ResourceKey>>> declaredRefs = new HashMap<>();
        for (Reference reference : definition.references()) {
            declaredRefs.put(reference.field(), new HashMap<>());
        }
        fields.put(type, declaredFields);
        referrers.put(type, declaredRefs);
        for (Resource resource : resources) {
            if (resource.type().equals(type)) {
                updateDeclared(resource, true);
            }
        }
    }

    /** Forgets the field and reference indexes of {@code type}. */
    void drop(String type) {
        fields.remove(type);
        referrers.remove(type);
    }

    /**
     * The resources of the list's type that may match {@code query}: the smallest candidate set among the type, the plan
     * scope, the equality and membership label requirements, and the declared field requirements. The result is a
     * superset of the matches. It may be the index's own set, so it is only read under the store's lock and not kept.
     */
    Collection<ResourceKey> candidates(ListQuery query) {
        String type = query.type();
        Choice best = Choice.of(List.of(byType.getOrDefault(type, Set.of())));

        boolean everyPlan = query.includeSubPlans() && query.plans().stream().anyMatch(PlanPath::coversEveryPlan);
        if (!query.plans().isEmpty() && !everyPlan) {
            NavigableMap<String, Set<ResourceKey>> plans = byPlan.getOrDefault(type, new TreeMap<>());
            List<Set<ResourceKey>> sets = new ArrayList<>();
            for (String plan : query.plans()) {
                sets.addAll(plans.subMap(plan, true, plan, true).values());
                if (query.includeSubPlans()) {
                    // every sub-plan name starts with "plan." and sorts before "plan/", the next character after '.'
                    sets.addAll(
                            plans.subMap(plan + ".", true, plan + "/", false).values());
                }
            }
            best = smaller(best, Choice.of(sets));
        }

        Map<String, Map<String, Set<ResourceKey>>> typeLabels = labels.getOrDefault(type, Map.of());
        for (LabelRequirement requirement : query.labelSelector().requirements()) {
            if (requirement.op() != LabelOp.EQUALS && requirement.op() != LabelOp.IN) {
                continue; // absence and negation do not narrow
            }
            Map<String, Set<ResourceKey>> values = typeLabels.getOrDefault(requirement.key(), Map.of());
            List<Set<ResourceKey>> sets = new ArrayList<>();
            for (String value : requirement.values()) {
                Set<ResourceKey> keys = values.get(value);
                if (keys != null) {
                    sets.add(keys);
                }
            }
            best = smaller(best, Choice.of(sets));
        }

        Map<String, FieldIndex> declaredFields = fields.getOrDefault(type, Map.of());
        for (FieldRequirement requirement : query.fieldSelector().requirements()) {
            FieldIndex index = declaredFields.get(requirement.path());
            if (index == null || requirement.op() == FieldOp.NE) {
                continue; // not indexed, or matches what is absent, which no index lists
            }
            List<Set<ResourceKey>> sets = fieldSets(index, requirement);
            if (sets != null) {
                best = smaller(best, Choice.of(sets));
            }
        }
        return best.union();
    }

    /** The keys of {@code type} resources with id {@code id}, in any plan; possibly expired, which the caller filters. */
    Collection<ResourceKey> withId(String type, String id) {
        return byId.getOrDefault(type, Map.of()).getOrDefault(id, Set.of());
    }

    /** The resources that hold {@code targetId} in the declared reference {@code field} of {@code type}. */
    Collection<ResourceKey> referrers(String type, String field, String targetId) {
        Map<String, Set<ResourceKey>> targets =
                referrers.getOrDefault(type, Map.of()).get(field);
        return targets == null ? Set.of() : targets.getOrDefault(targetId, Set.of());
    }

    // ---- planning
    // -----------------------------------------------------------------------------------------------------

    private static Choice smaller(Choice current, Choice candidate) {
        return candidate.size() < current.size() ? candidate : current;
    }

    /**
     * The sets that answer one field requirement, a superset of the resources it matches; null when the index cannot
     * narrow it, as for dates, which are equal and ordered in other ways than their text.
     */
    private static List<Set<ResourceKey>> fieldSets(FieldIndex index, FieldRequirement requirement) {
        if (requirement.op().isRange()) {
            return requirement.rangeKind() == Selectors.Kind.NUMBER
                    ? range(index.numbers, requirement.op(), Selectors.number(requirement.value()))
                    : null;
        }
        if (requirement.kind() == Selectors.Kind.TIME) {
            return null;
        }
        List<Set<ResourceKey>> sets = new ArrayList<>();
        for (String value : requirement.values()) {
            Set<ResourceKey> keys = index.texts.get(value);
            if (keys != null) {
                sets.add(keys);
            }
            // a number equals the value however it is written: 1 and 1.0
            BigDecimal number = Selectors.number(value);
            Set<ResourceKey> numeric = number == null ? null : index.numbers.get(number);
            if (numeric != null) {
                sets.add(numeric);
            }
        }
        return sets;
    }

    private static <K extends Comparable<K>> List<Set<ResourceKey>> range(
            NavigableMap<K, Set<ResourceKey>> map, FieldOp op, K bound) {
        NavigableMap<K, Set<ResourceKey>> part = switch (op) {
            case LT -> map.headMap(bound, false);
            case LE -> map.headMap(bound, true);
            case GT -> map.tailMap(bound, false);
            case GE -> map.tailMap(bound, true);
            default -> map; // only range operators reach here
        };
        return List.copyOf(part.values());
    }

    // ---- maintenance helpers
    // ------------------------------------------------------------------------------------------

    private static <K> void put(Map<K, Set<ResourceKey>> map, K key, ResourceKey resource) {
        map.computeIfAbsent(key, k -> new HashSet<>()).add(resource);
    }

    private static <K> void drop(Map<K, Set<ResourceKey>> map, K key, ResourceKey resource) {
        if (map == null) {
            return;
        }
        Set<ResourceKey> keys = map.get(key);
        if (keys != null) {
            keys.remove(resource);
            if (keys.isEmpty()) {
                map.remove(key);
            }
        }
    }

    private static void indexValues(FieldIndex index, JsonNode value, ResourceKey key, boolean add) {
        if (value == null || value.isNull()) {
            return;
        }
        if (value.isArray()) {
            for (JsonNode element : value) {
                indexScalar(index, element, key, add);
            }
        } else {
            indexScalar(index, value, key, add);
        }
    }

    private static void indexScalar(FieldIndex index, JsonNode node, ResourceKey key, boolean add) {
        if (node == null || node.isNull()) {
            return;
        }
        String text = node.isString() ? node.stringValue() : node.toString();
        if (add) {
            put(index.texts, text, key);
            if (node.isNumber()) {
                put(index.numbers, node.decimalValue(), key);
            }
        } else {
            drop(index.texts, text, key);
            if (node.isNumber()) {
                drop(index.numbers, node.decimalValue(), key);
            }
        }
    }

    private static List<String> referenceTargets(JsonNode value) {
        List<String> targets = new ArrayList<>();
        if (value == null || value.isNull()) {
            return targets;
        }
        if (value.isArray()) {
            for (JsonNode element : value) {
                if (element != null && !element.isNull()) {
                    targets.add(element.isString() ? element.stringValue() : element.toString());
                }
            }
        } else {
            targets.add(value.isString() ? value.stringValue() : value.toString());
        }
        return targets;
    }
}
