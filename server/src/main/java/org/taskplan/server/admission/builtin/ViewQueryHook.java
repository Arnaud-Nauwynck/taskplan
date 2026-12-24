package org.taskplan.server.admission.builtin;

import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.taskplan.server.admission.AdmissionHook;
import org.taskplan.server.admission.AdmissionRequest;
import org.taskplan.server.admission.AdmissionResponse;
import org.taskplan.server.core.ApiException;
import org.taskplan.server.core.Selectors;
import org.taskplan.server.core.TextSearch;
import org.taskplan.server.core.TypeCatalog;
import org.taskplan.server.core.TypeDefinition;
import tools.jackson.databind.JsonNode;

/**
 * Built-in hook {@code view-query-check} (PRD.md, Saved queries): a {@code view} is a stored query over a target type, so
 * its {@code labelSelector}, {@code fieldSelector}, {@code sort} and {@code q} must parse at write time, name only fields
 * the target type can filter or sort on, and stay within the list limits. A bad view is rejected with 422 instead of
 * failing every later run. Validating, so it never changes the object.
 */
public final class ViewQueryHook implements AdmissionHook {

    /** Name the resource naming this hook uses ({@code builtin: view-query-check}). */
    public static final String NAME = "view-query-check";

    /** Type of the saved queries this hook checks. */
    public static final String VIEW_TYPE = "view";

    /** Most requirements a selector may hold (PRD.md, Query surface). */
    static final int MAX_REQUIREMENTS = 20;

    /** Most sort keys a query may hold (PRD.md, Query surface). */
    static final int MAX_SORT_KEYS = 10;

    /** Longest full-text query, in characters, and most terms it may hold (PRD.md, Query surface). */
    static final int MAX_Q_CHARS = 256;

    static final int MAX_Q_TERMS = 16;

    private final TypeCatalog types;

    public ViewQueryHook(TypeCatalog types) {
        this.types = types;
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
        JsonNode view = request.object();
        if (view == null) {
            return AdmissionResponse.allow();
        }
        String targetType = TaskClosing.text(view, "targetType");
        if (targetType == null || targetType.isBlank()) {
            // the schema requires targetType; a missing one is reported by the type check, not here
            return AdmissionResponse.allow();
        }
        if (!types.contains(targetType)) {
            return AdmissionResponse.deny(422, "targetType '" + targetType + "' is not a registered type");
        }
        TypeDefinition target = types.get(targetType);
        try {
            checkSelectors(view, target);
        } catch (ApiException | IllegalArgumentException e) {
            return AdmissionResponse.deny(422, "invalid view query: " + e.getMessage());
        }
        return AdmissionResponse.allow();
    }

    private static void checkSelectors(JsonNode view, TypeDefinition target) {
        Selectors.LabelSelector labels = Selectors.LabelSelector.parse(TaskClosing.text(view, "labelSelector"));
        if (labels.requirements().size() > MAX_REQUIREMENTS) {
            throw new IllegalArgumentException("labelSelector has more than " + MAX_REQUIREMENTS + " requirements");
        }
        Selectors.FieldSelector fields = Selectors.FieldSelector.parse(TaskClosing.text(view, "fieldSelector"));
        if (fields.requirements().size() > MAX_REQUIREMENTS) {
            throw new IllegalArgumentException("fieldSelector has more than " + MAX_REQUIREMENTS + " requirements");
        }
        List<Selectors.SortKey> sort = Selectors.SortKey.parse(TaskClosing.text(view, "sort"));
        if (sort.size() > MAX_SORT_KEYS) {
            throw new IllegalArgumentException("sort has more than " + MAX_SORT_KEYS + " keys");
        }
        String q = TaskClosing.text(view, "q");
        if (q != null && !q.isEmpty()) {
            if (q.length() > MAX_Q_CHARS) {
                throw new IllegalArgumentException("q has more than " + MAX_Q_CHARS + " characters");
            }
            TextSearch text = TextSearch.parse(q, target.textFields());
            if (text.terms().size() > MAX_Q_TERMS) {
                throw new IllegalArgumentException("q has more than " + MAX_Q_TERMS + " terms");
            }
        }
        checkDeclared(target, fields, sort);
        fields.typedBy(target); // operators and values must fit the field types
    }

    /**
     * Rejects a field selector or sort key on a body field the target type does not declare as indexed. Mirrors the list
     * check, so a view that lists fine in the CLI and UI is accepted here too. System fields are always available.
     */
    private static void checkDeclared(
            TypeDefinition target, Selectors.FieldSelector fields, List<Selectors.SortKey> sort) {
        Set<String> filterable = new HashSet<>(Selectors.systemFields());
        Set<String> sortable = new HashSet<>(Selectors.systemFields());
        for (String declared : target.indexedFields()) {
            String path = declared.endsWith("[]") ? declared.substring(0, declared.length() - 2) : declared;
            filterable.add(path);
            if (!declared.endsWith("[]")) {
                sortable.add(path);
            }
        }
        for (Selectors.FieldRequirement requirement : fields.requirements()) {
            if (!filterable.contains(requirement.path())) {
                throw new IllegalArgumentException("field '" + requirement.path()
                        + "' is not declared as indexed in type '" + target.name() + "'");
            }
        }
        for (Selectors.SortKey key : sort) {
            if (!sortable.contains(key.path())) {
                throw new IllegalArgumentException(
                        "field '" + key.path() + "' cannot be sorted on in type '" + target.name() + "'");
            }
        }
    }
}
