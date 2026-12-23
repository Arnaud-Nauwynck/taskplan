package org.taskplan.server.core;

/**
 * A reference from a dependent to the object that owns it (PRD.md, Garbage collection). The owner is named by type and
 * id only and resolved from the dependent's plan: it must be in the same plan or an ancestor, as for references.
 *
 * @param type type of the owner
 * @param id id of the owner
 */
public record OwnerReference(String type, String id) {

    public OwnerReference {
        ResourceNames.checkType(type);
        if (id == null || id.isBlank()) {
            throw new ResourceValidationException("ownerReferences.id must not be blank");
        }
    }
}
