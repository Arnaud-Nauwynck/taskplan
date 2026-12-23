package org.taskplan.server.admission.builtin;

import java.util.List;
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
 * Built-in hook {@code privileged-fields} (PRD.md, Privileged task fields; spec-d6): {@code preprompt},
 * {@code contextCommands} and {@code shellCommand} of a task are prompt and command injection vectors, so only principals holding the
 * {@link Verb#SET_PRIVILEGED_FIELDS} verb on {@code task} may set or change them. The check applies to every principal,
 * the task holder included.
 *
 * <p>A field counts as set when it is neither missing, null, the empty string nor an empty list. A create may therefore
 * carry empty values for everyone; an update is checked only when it changes a field, so a patch that touches only
 * {@code status} never trips the rule. Clearing a non-empty field is a change and needs the verb.
 *
 * <p>The principal is the one of the current request ({@link Principals#current()}); a write with no principal is an
 * in-process call made by the server itself, which is not checked. Rejections are 403 {@code admission_denied} and name
 * the fields. Validating: it never changes the object.
 */
public final class PrivilegedFieldsHook implements AdmissionHook {

    /** Name the resource naming this hook uses ({@code builtin: privileged-fields}). */
    public static final String NAME = "privileged-fields";

    /** Type whose privileged fields this hook guards. */
    static final String TASK_TYPE = "task";

    /** The fields only principals with {@link Verb#SET_PRIVILEGED_FIELDS} may set. */
    static final List<String> FIELDS = List.of("preprompt", "contextCommands", "shellCommand");

    private final Authorizer authorizer;

    /** @param authorizer decides whether the principal of the request holds the verb on {@code task} */
    public PrivilegedFieldsHook(Authorizer authorizer) {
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
        if (!TASK_TYPE.equals(request.type()) || request.object() == null) {
            return AdmissionResponse.allow();
        }
        List<String> changed = changedFields(request);
        if (changed.isEmpty()) {
            return AdmissionResponse.allow();
        }
        Principal principal = Principals.current().orElse(null);
        if (principal == null || authorizer.allows(principal, TASK_TYPE, Verb.SET_PRIVILEGED_FIELDS)) {
            return AdmissionResponse.allow();
        }
        return AdmissionResponse.deny(
                403,
                "setting " + String.join(" and ", changed) + " on a task needs the set-privileged-fields verb on task");
    }

    /** The privileged fields the write sets or changes, in {@link #FIELDS} order. */
    private static List<String> changedFields(AdmissionRequest request) {
        return FIELDS.stream()
                .filter(field -> !Objects.equals(
                        normalized(request.object().get(field)),
                        request.oldObject() == null
                                ? null
                                : normalized(request.oldObject().get(field))))
                .toList();
    }

    /** The value a field holds for the purpose of the rule: null when missing, null, blank or an empty list. */
    private static JsonNode normalized(JsonNode value) {
        if (value == null || value.isNull()) {
            return null;
        }
        if (value.isString() && value.stringValue().isEmpty()) {
            return null;
        }
        if (value.isArray() && value.isEmpty()) {
            return null;
        }
        return value;
    }
}
