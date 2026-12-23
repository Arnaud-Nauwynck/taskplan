package org.taskplan.server.core;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import org.taskplan.server.core.Selectors.FieldSelector;
import org.taskplan.server.core.Selectors.LabelSelector;
import org.taskplan.server.core.Selectors.SortKey;

/**
 * A list request within one type.
 *
 * @param type resource type to list
 * @param plans plan paths to list from; empty means every plan
 * @param includeSubPlans when true, each plan also matches its sub-plans (inherited listing, PRD.md plan semantics)
 * @param labelSelector label requirements every listed resource must satisfy
 * @param fieldSelector field requirements (system fields and body fields) every listed resource must satisfy
 * @param sort sort keys; empty means the default order, {@code createdTime} ascending. Ties are broken by plan and id.
 * @param limit maximum items per page, or 0 for no limit
 * @param continueToken opaque token from a previous page, or null for the first page
 * @param textSearch the full-text condition ({@code q=}); {@link TextSearch#NONE} for none
 */
public record ListQuery(
        String type,
        Set<String> plans,
        boolean includeSubPlans,
        LabelSelector labelSelector,
        FieldSelector fieldSelector,
        List<SortKey> sort,
        int limit,
        String continueToken,
        TextSearch textSearch) {

    /** Sort order when a query names none. */
    public static final List<SortKey> DEFAULT_SORT = List.of(new SortKey("createdTime", false));

    public ListQuery {
        ResourceNames.checkType(type);
        plans = plans == null ? Set.of() : Set.copyOf(plans);
        labelSelector = labelSelector == null ? LabelSelector.NONE : labelSelector;
        fieldSelector = fieldSelector == null ? FieldSelector.NONE : fieldSelector;
        sort = sort == null ? List.of() : List.copyOf(sort);
        textSearch = textSearch == null ? TextSearch.NONE : textSearch;
        if (limit < 0) {
            throw new IllegalArgumentException("limit must be non-negative");
        }
    }

    /** A query without a full-text condition. */
    public ListQuery(
            String type,
            Set<String> plans,
            boolean includeSubPlans,
            LabelSelector labelSelector,
            FieldSelector fieldSelector,
            List<SortKey> sort,
            int limit,
            String continueToken) {
        this(type, plans, includeSubPlans, labelSelector, fieldSelector, sort, limit, continueToken, TextSearch.NONE);
    }

    /** A query with equality selectors given as maps and no sort; the form used before selectors existed. */
    public ListQuery(
            String type,
            Set<String> plans,
            boolean includeSubPlans,
            Map<String, String> labelEquals,
            Map<String, String> fieldEquals,
            int limit,
            String continueToken) {
        this(
                type,
                plans,
                includeSubPlans,
                labelEquals == null ? null : LabelSelector.equalTo(labelEquals),
                fieldEquals == null ? null : FieldSelector.equalTo(fieldEquals),
                List.of(),
                limit,
                continueToken);
    }

    /** All resources of {@code type} in every plan. */
    public static ListQuery all(String type) {
        return new ListQuery(type, null, false, null, null, List.of(), 0, null);
    }

    /** The same query restricted to {@code scope} plans. */
    public ListQuery withPlans(Set<String> scope) {
        return new ListQuery(
                type, scope, includeSubPlans, labelSelector, fieldSelector, sort, limit, continueToken, textSearch);
    }

    /**
     * A canonical text of the query without its paging position. A continue token carries a hash of it, so a token
     * cannot be replayed against a different query.
     */
    public String fingerprint() {
        return type
                + "|plans="
                + new TreeSet<>(plans)
                + "|sub="
                + includeSubPlans
                + "|labels="
                + labelSelector.canonical()
                + "|fields="
                + fieldSelector.canonical()
                + "|sort="
                + (sort.isEmpty() ? DEFAULT_SORT : sort)
                + "|"
                + textSearch.canonical();
    }
}
