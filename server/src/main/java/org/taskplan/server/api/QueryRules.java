package org.taskplan.server.api;

import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.taskplan.server.core.ApiExceptions.InvalidException;
import org.taskplan.server.core.ErrorCode;
import org.taskplan.server.core.Selectors;
import org.taskplan.server.core.TypeCatalog;
import org.taskplan.server.core.TypeDefinition;

/** The rules every list, watch and route shares, whichever entry point serves it. */
public final class QueryRules {

    /** Largest page a list request may ask for. */
    public static final int MAX_PAGE_SIZE = 500;

    private QueryRules() {}

    /**
     * The definition of {@code type}, after the scope check: a root-scoped type lives only in the root plan.
     *
     * @throws UnknownTypeException (404) when the type is not registered
     */
    public static TypeDefinition definitionFor(TypeCatalog types, String plan, String type) {
        TypeDefinition definition = types.get(type);
        if (definition.scope() == TypeDefinition.Scope.ROOT && !TypeCatalog.ROOT_PLAN.equals(plan)) {
            throw new InvalidException("type '" + type + "' lives only in the root plan, not in '" + plan + "'");
        }
        return definition;
    }

    /**
     * The inherit flag of a list or watch. {@code subtree=true} selects the plan and all its sub-plans instead, so it is
     * exclusive with {@code inherit=true}; without {@code inherit}, the default is true, or false with a subtree.
     */
    static boolean inheritFor(Boolean inherit, boolean subtree) {
        if (subtree && Boolean.TRUE.equals(inherit)) {
            throw new InvalidException("inherit and subtree are exclusive");
        }
        return inherit == null ? !subtree : inherit;
    }

    /**
     * Rejects a field selector or sort key that names a body field the type does not declare as indexed. System fields are
     * always available.
     *
     * @return {@code fields} with each field compared as the type's schema types it; filter with this one
     * @throws InvalidException {@code field_not_indexed} (400) for an undeclared field, {@code invalid} (400) for an
     *     operator or value that does not fit the field's type
     */
    public static Selectors.FieldSelector checkDeclared(
            TypeDefinition definition, Selectors.FieldSelector fields, List<Selectors.SortKey> keys) {
        Set<String> filterable = new HashSet<>(Selectors.systemFields());
        Set<String> sortable = new HashSet<>(Selectors.systemFields());
        for (String declared : definition.indexedFields()) {
            String path = declared.endsWith("[]") ? declared.substring(0, declared.length() - 2) : declared;
            filterable.add(path);
            if (!declared.endsWith("[]")) {
                sortable.add(path);
            }
        }
        int position = 0;
        for (Selectors.FieldRequirement requirement : fields.requirements()) {
            position++;
            if (!filterable.contains(requirement.path())) {
                throw notIndexed("field '" + requirement.path() + "' is not declared as indexed in type '"
                        + definition.name() + "' (fieldSelector requirement " + position + ")");
            }
        }
        position = 0;
        for (Selectors.SortKey key : keys) {
            position++;
            if (!sortable.contains(key.path())) {
                throw notIndexed("field '" + key.path() + "' cannot be sorted on in type '" + definition.name()
                        + "' (sort key " + position + ")");
            }
        }
        return fields.typedBy(definition);
    }

    private static InvalidException notIndexed(String detail) {
        return new InvalidException(ErrorCode.FIELD_NOT_INDEXED, detail, List.of());
    }
}
