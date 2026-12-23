package org.taskplan.server.admission.builtin;

import java.util.Objects;
import org.taskplan.server.admission.AdmissionHook;
import org.taskplan.server.admission.AdmissionRequest;
import org.taskplan.server.admission.AdmissionResponse;
import org.taskplan.server.security.Authorizer;
import org.taskplan.server.security.Principal;
import org.taskplan.server.security.Principals;
import org.taskplan.server.security.Verb;
import tools.jackson.databind.JsonNode;

/**
 * Built-in hook {@code lease-holder-check} (PRD.md, Built-in type: lease): only the holder of a lease may renew it (patch or
 * replace) or release it (delete); an admin may do both too. Creating a lease is not checked here: the uniqueness of its id
 * is the lock, and an expired lease is absent. {@code resourceType} is immutable. A non-holder is refused with 409.
 *
 * <p>The principal is the one of the current request. A write with no current principal is an in-process call made by the
 * server itself (an operator's leader lock) and is not checked, as for {@link CommentAuthorCheckHook}. Validating: it never
 * changes the object.
 */
public final class LeaseHolderCheckHook implements AdmissionHook {

    /** Name the resource naming this hook uses ({@code builtin: lease-holder-check}). */
    public static final String NAME = "lease-holder-check";

    /** Type this hook guards. */
    static final String LEASE_TYPE = "lease";

    private final Authorizer authorizer;

    /** @param authorizer decides whether the current principal is an admin (holds {@code manage-security} everywhere) */
    public LeaseHolderCheckHook(Authorizer authorizer) {
        this.authorizer = Objects.requireNonNull(authorizer, "authorizer");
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
        if (!LEASE_TYPE.equals(request.type()) || request.oldObject() == null) {
            // a create takes a free id: nothing is held to guard
            return AdmissionResponse.allow();
        }
        Principal principal = Principals.current().orElse(null);
        // The system principal is the server acting for itself (the garbage collector's cascade), not a user.
        if (principal == null || principal.kind() == Principal.PrincipalKind.SYSTEM) {
            return AdmissionResponse.allow();
        }
        boolean holder = principal.id().equals(textOf(request.oldObject().get("holder")));
        boolean admin = authorizer.allowsAllTypes(principal, Verb.MANAGE_SECURITY);
        if (request.verb() == AdmissionRequest.Verb.DELETE) {
            if (holder || admin) {
                return AdmissionResponse.allow();
            }
            return AdmissionResponse.deny(
                    409, "the lease is held by another principal; only its holder or an admin may release it");
        }
        if (request.object() == null) {
            return AdmissionResponse.allow();
        }
        if (!Objects.equals(
                request.object().get("resourceType"), request.oldObject().get("resourceType"))) {
            return AdmissionResponse.deny(422, "field 'resourceType' of a lease is immutable");
        }
        if (!holder && !admin) {
            return AdmissionResponse.deny(
                    409, "the lease is held by another principal; only its holder or an admin may renew it");
        }
        return AdmissionResponse.allow();
    }

    private static String textOf(JsonNode node) {
        return node == null || !node.isString() ? null : node.stringValue();
    }
}
