package org.taskplan.server.admission.builtin;

import java.util.LinkedHashSet;
import java.util.Set;
import java.util.regex.Pattern;
import org.taskplan.server.admission.AdmissionHook;
import org.taskplan.server.admission.AdmissionRequest;
import org.taskplan.server.admission.AdmissionResponse;
import org.taskplan.server.core.ErrorCode;
import org.taskplan.server.core.Plans;
import org.taskplan.server.core.TypeCatalog;
import org.taskplan.server.core.TypeDefinition.IdStrategy;
import org.taskplan.server.core.TypeDefinition.Reference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * Built-in hook {@code reference-visibility} (PRD.md, built-in hook table and Plan rules): every reference field declared by
 * the type ({@code references} in its definition) must name an object that exists and is visible from the writing object's
 * plan (the same plan or an ancestor, never a child or sibling), and must use the canonical id form, so {@code :123} is
 * rejected. An object may not reference itself. Rejections are 422 {@code invalid_reference} and name the field and the id.
 *
 * <p>Only references the write adds or changes are checked. A reference left dangling by an earlier delete is reported by
 * the DAG validator operator; checking it again on every unrelated edit would lock the object until someone repairs the
 * reference, which is exactly what the operator is for.
 *
 * <p>Validating: it never changes the object.
 */
public final class ReferenceVisibilityHook implements AdmissionHook {

    /** Name the resource naming this hook uses ({@code builtin: reference-visibility}). */
    public static final String NAME = "reference-visibility";

    /** Canonical day id {@code yyyy-mm-dd:N}; anything else (such as {@code :123}) is a short form. */
    static final Pattern DAY_ID = Pattern.compile("\\d{4}-\\d{2}-\\d{2}:\\d+");

    /** Type of the artifacts a task's {@code outputRefs} may name. */
    static final String ARTIFACT_TYPE = "artifact";

    /** The {@code outputRefs} entry kind whose {@code ref} is an artifact id (PRD.md, D10). */
    static final String ARTIFACT_KIND = "artifact";

    /** The task field holding the output references (PRD.md, D10). */
    static final String OUTPUT_REFS_FIELD = "outputRefs";

    /** The task type, whose {@code outputRefs} are checked. */
    static final String TASK_TYPE = "task";

    private final TypeCatalog types;
    private final Plans plans;

    /**
     * @param types the registered types, for the reference fields of each type and the id strategy of each target
     * @param plans visibility of objects from a plan (same plan or ancestor)
     */
    public ReferenceVisibilityHook(TypeCatalog types, Plans plans) {
        this.types = types;
        this.plans = plans;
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
        if (request.object() == null || !types.contains(request.type())) {
            // A delete has no object to check; an unknown type is rejected by the type checks before admission.
            return AdmissionResponse.allow();
        }
        for (Reference reference : types.get(request.type()).references()) {
            Set<String> before = idsOf(request.oldObject(), reference);
            for (String id : idsOf(request.object(), reference)) {
                if (before.contains(id)) {
                    continue;
                }
                AdmissionResponse rejection = check(request, reference, id);
                if (rejection != null) {
                    return rejection;
                }
            }
        }
        return checkOutputRefs(request);
    }

    /**
     * Artifact entries of a task's {@code outputRefs} (D10) are references too: each new {@code artifact} ref must name an
     * artifact visible from the task's plan. Branch, pull request and URL refs are free text and are not checked here.
     */
    private AdmissionResponse checkOutputRefs(AdmissionRequest request) {
        if (!TASK_TYPE.equals(request.type())) {
            return AdmissionResponse.allow();
        }
        Set<String> before = artifactRefsOf(request.oldObject());
        for (String ref : artifactRefsOf(request.object())) {
            if (before.contains(ref)) {
                continue;
            }
            if (plans.findVisible(ARTIFACT_TYPE, request.plan(), ref).isEmpty()) {
                return invalid("reference 'outputRefs' names " + ARTIFACT_TYPE + " '" + ref
                        + "' which does not exist or is not visible from plan '" + request.plan()
                        + "' (the same plan or an ancestor)");
            }
        }
        return AdmissionResponse.allow();
    }

    /** The {@code ref} of every {@code artifact} entry of {@code outputRefs} in a wire-form object. */
    private static Set<String> artifactRefsOf(ObjectNode object) {
        Set<String> refs = new LinkedHashSet<>();
        JsonNode outputRefs = object == null ? null : object.get(OUTPUT_REFS_FIELD);
        if (outputRefs == null || !outputRefs.isArray()) {
            return refs;
        }
        for (JsonNode entry : outputRefs) {
            JsonNode kind = entry.get("kind");
            JsonNode ref = entry.get("ref");
            if (kind != null
                    && kind.isString()
                    && ARTIFACT_KIND.equals(kind.stringValue())
                    && ref != null
                    && ref.isString()) {
                refs.add(ref.stringValue());
            }
        }
        return refs;
    }

    /** The rejection for one new reference, or null when it is valid. */
    private AdmissionResponse check(AdmissionRequest request, Reference reference, String id) {
        String field = reference.field();
        if (reference.targetType().equals(request.type()) && id.equals(request.id())) {
            return invalid("reference '" + field + "' names the object itself");
        }
        if (types.contains(reference.targetType())
                && types.get(reference.targetType()).idStrategy() == IdStrategy.DAY
                && !DAY_ID.matcher(id).matches()) {
            return invalid("reference '" + field + "' must be the canonical id yyyy-mm-dd:N, got '" + id
                    + "' (short forms such as :123 are not accepted)");
        }
        if (plans.findVisible(reference.targetType(), request.plan(), id).isEmpty()) {
            return invalid("reference '" + field + "' names " + reference.targetType() + " '" + id
                    + "' which does not exist or is not visible from plan '" + request.plan()
                    + "' (the same plan or an ancestor)");
        }
        return null;
    }

    private static AdmissionResponse invalid(String message) {
        return AdmissionResponse.deny(ErrorCode.INVALID_REFERENCE, 422, message);
    }

    /**
     * The ids a reference field holds in a wire-form object: the value of a single reference, every text item of a list.
     * Empty when the object is absent or the field is null or missing.
     */
    private static Set<String> idsOf(ObjectNode object, Reference reference) {
        Set<String> ids = new LinkedHashSet<>();
        JsonNode value = object == null ? null : object.get(reference.field());
        if (value == null || value.isNull()) {
            return ids;
        }
        if (value.isArray()) {
            for (JsonNode item : value) {
                if (item.isString()) {
                    ids.add(item.stringValue());
                }
            }
        } else if (value.isString()) {
            ids.add(value.stringValue());
        }
        return ids;
    }
}
