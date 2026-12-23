package org.taskplan.server.core;

import java.util.Map;
import java.util.Set;

/**
 * A list request within one type.
 *
 * @param type resource type to list
 * @param plans plan paths to list from; empty means every plan
 * @param includeSubPlans when true, each plan also matches its sub-plans (inherited listing, PRD.md plan semantics)
 * @param labelSelector every entry must equal the resource's label with that key
 * @param fieldSelector every entry must equal the top-level body field with that name (strings compared as text,
 *     other values by their JSON text)
 * @param limit maximum items per page, or 0 for no limit
 * @param continueToken opaque token from a previous page, or null for the first page
 */
public record ListQuery(
        String type,
        Set<String> plans,
        boolean includeSubPlans,
        Map<String, String> labelSelector,
        Map<String, String> fieldSelector,
        int limit,
        String continueToken) {

    public ListQuery {
        ResourceNames.checkType(type);
        plans = plans == null ? Set.of() : Set.copyOf(plans);
        labelSelector = labelSelector == null ? Map.of() : Map.copyOf(labelSelector);
        fieldSelector = fieldSelector == null ? Map.of() : Map.copyOf(fieldSelector);
        if (limit < 0) {
            throw new IllegalArgumentException("limit must be non-negative");
        }
    }

    /** All resources of {@code type} in every plan. */
    public static ListQuery all(String type) {
        return new ListQuery(type, null, false, null, null, 0, null);
    }
}
