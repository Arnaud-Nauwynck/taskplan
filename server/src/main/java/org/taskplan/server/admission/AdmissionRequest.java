package org.taskplan.server.admission;

import java.util.Objects;
import tools.jackson.databind.node.ObjectNode;

/**
 * What a hook is asked to decide (PRD.md, Admission hooks). The objects are copies: a hook cannot change what the chain
 * persists except through the patch of its {@link AdmissionResponse}.
 *
 * @param uid correlation id of the request
 * @param verb the write being attempted
 * @param type resource type
 * @param plan plan of the resource
 * @param id resource id
 * @param user principal making the write
 * @param object the resource as it will be stored (wire form), or null for a delete
 * @param oldObject the stored resource before the write (wire form), or null on create
 * @param dryRun true when the write will not be persisted
 */
public record AdmissionRequest(
        String uid,
        Verb verb,
        String type,
        String plan,
        String id,
        String user,
        ObjectNode object,
        ObjectNode oldObject,
        boolean dryRun) {

    /** The writes the chain runs for. */
    public enum Verb {
        CREATE,
        REPLACE,
        PATCH,
        DELETE
    }

    public AdmissionRequest {
        Objects.requireNonNull(uid, "uid");
        Objects.requireNonNull(verb, "verb");
        Objects.requireNonNull(type, "type");
        Objects.requireNonNull(plan, "plan");
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(user, "user");
    }
}
