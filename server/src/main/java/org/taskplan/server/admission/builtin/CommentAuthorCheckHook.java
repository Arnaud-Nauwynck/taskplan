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
 * Built-in hook {@code comment-author-check} (PRD.md, Built-in type: comment): only the author of a comment (its
 * {@code createdBy}) may change its {@code body} or delete it; an admin may do both too. {@code kind} and {@code task} are
 * immutable. Editing another author's body is a 409, deleting is a 403, and changing an immutable field is a 422.
 *
 * <p>The author is the principal of the write as recorded by the store ({@link AdmissionRequest#user()}); the admin test
 * uses the principal of the current request. A write with no current principal is an in-process call made by the server
 * itself and is not checked, as for {@link PrivilegedFieldsHook}. Validating: it never changes the object.
 */
public final class CommentAuthorCheckHook implements AdmissionHook {

    /** Name the resource naming this hook uses ({@code builtin: comment-author-check}). */
    public static final String NAME = "comment-author-check";

    /** Type this hook guards. */
    static final String COMMENT_TYPE = "comment";

    /** Fields that never change after create. */
    static final String[] IMMUTABLE = {"kind", "task"};

    private final Authorizer authorizer;

    /** @param authorizer decides whether the current principal is an admin (holds {@code manage-security} everywhere) */
    public CommentAuthorCheckHook(Authorizer authorizer) {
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
        if (!COMMENT_TYPE.equals(request.type()) || request.oldObject() == null) {
            // creates have no previous state to guard
            return AdmissionResponse.allow();
        }
        Principal principal = Principals.current().orElse(null);
        // The system principal is the server acting for itself (the garbage collector's cascade), not a user.
        if (principal == null || principal.kind() == Principal.PrincipalKind.SYSTEM) {
            return AdmissionResponse.allow();
        }
        boolean author = request.user().equals(textOf(request.oldObject().get("createdBy")));
        boolean admin = authorizer.allowsAllTypes(principal, Verb.MANAGE_SECURITY);
        if (request.verb() == AdmissionRequest.Verb.DELETE) {
            if (author || admin) {
                return AdmissionResponse.allow();
            }
            return AdmissionResponse.deny(403, "only the author of a comment or an admin may delete it");
        }
        if (request.object() == null) {
            return AdmissionResponse.allow();
        }
        for (String field : IMMUTABLE) {
            if (!Objects.equals(request.object().get(field), request.oldObject().get(field))) {
                return AdmissionResponse.deny(422, "field '" + field + "' of a comment is immutable");
            }
        }
        boolean bodyChanged = !Objects.equals(
                request.object().get("body"), request.oldObject().get("body"));
        if (bodyChanged && !author && !admin) {
            return AdmissionResponse.deny(409, "only the author of a comment or an admin may edit its body");
        }
        return AdmissionResponse.allow();
    }

    private static String textOf(JsonNode node) {
        return node == null || !node.isString() ? null : node.stringValue();
    }
}
