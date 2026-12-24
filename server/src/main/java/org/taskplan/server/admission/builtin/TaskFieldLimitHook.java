package org.taskplan.server.admission.builtin;

import java.util.Objects;
import java.util.Set;
import org.taskplan.server.admission.AdmissionHook;
import org.taskplan.server.admission.AdmissionRequest;
import org.taskplan.server.admission.AdmissionResponse;
import org.taskplan.server.core.ErrorCode;
import org.taskplan.server.core.ResourceKey;
import org.taskplan.server.core.ResourceStore;
import org.taskplan.server.security.Authorizer;
import org.taskplan.server.security.BuiltinRoles;
import org.taskplan.server.security.Principal;
import org.taskplan.server.security.Principals;
import org.taskplan.server.security.Verb;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * Built-in hook {@code task-field-limit} (PRD.md, Security, field-level permissions decision): what the {@code agent} and
 * {@code runner} roles may patch of a task. It applies only to a principal whose right to patch tasks comes from no other
 * role, so a planner who also runs agents is not limited.
 *
 * <ul>
 *   <li>a runner reports on a run: the status, the outputs, the release of the task's workspace binding, and the label
 *       {@code review=required} on a task with no {@code review} label, when it may not complete it;
 *   <li>an agent writes the tasks it holds (the lease of {@code resourceType: task} with the task's id names it), and no
 *       other.
 * </ul>
 *
 * <p>A principal with both roles is allowed what either allows. Rejections are 403. Validating: it never changes the object.
 */
public final class TaskFieldLimitHook implements AdmissionHook {

    /** Name the resource naming this hook uses ({@code builtin: task-field-limit}). */
    public static final String NAME = "task-field-limit";

    static final String TASK_TYPE = "task";

    private static final Set<String> LIMITED_ROLES = Set.of(BuiltinRoles.AGENT, BuiltinRoles.RUNNER);

    /** The members of a task a runner may change; {@code version} and {@code updated*} are the server's. */
    private static final Set<String> RUNNER_FIELDS =
            Set.of("status", "closeReason", "outputSummary", "outputFiles", "outputRefs", "workspace");

    private final ResourceStore store;
    private final Authorizer authorizer;

    public TaskFieldLimitHook(ResourceStore store, Authorizer authorizer) {
        this.store = Objects.requireNonNull(store, "store");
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

    /** An agent's claim can be taken or lost while the write is on its way. */
    @Override
    public boolean atCommit() {
        return true;
    }

    @Override
    public AdmissionResponse review(AdmissionRequest request) {
        ObjectNode object = request.object();
        ObjectNode old = request.oldObject();
        if (!TASK_TYPE.equals(request.type()) || object == null || old == null) {
            return AdmissionResponse.allow();
        }
        Principal principal = Principals.current().orElse(null);
        if (principal == null || principal.kind() == Principal.PrincipalKind.SYSTEM) {
            return AdmissionResponse.allow();
        }
        Set<String> roles = authorizer.rolesGranting(principal, TASK_TYPE, Verb.PATCH);
        if (roles.isEmpty() || !LIMITED_ROLES.containsAll(roles)) {
            return AdmissionResponse.allow();
        }
        if (roles.contains(BuiltinRoles.RUNNER) && onlyRunnerFields(object, old)) {
            return AdmissionResponse.allow();
        }
        if (roles.contains(BuiltinRoles.AGENT) && holds(principal, request)) {
            return AdmissionResponse.allow();
        }
        return AdmissionResponse.deny(
                ErrorCode.FORBIDDEN,
                403,
                "forbidden: " + principal.id() + " may "
                        + (roles.contains(BuiltinRoles.AGENT)
                                ? "only change a task it holds; claim task '" + request.id() + "' first"
                                : "only report the status and outputs of a task"));
    }

    private static boolean onlyRunnerFields(ObjectNode object, ObjectNode old) {
        for (String field : object.propertyNames()) {
            if (changed(field, object, old)) {
                return false;
            }
        }
        for (String field : old.propertyNames()) {
            if (changed(field, object, old)) {
                return false;
            }
        }
        return true;
    }

    private static boolean changed(String field, ObjectNode object, ObjectNode old) {
        return !RUNNER_FIELDS.contains(field)
                && !"version".equals(field)
                && !"updatedTime".equals(field)
                && !"updatedBy".equals(field)
                && !("labels".equals(field) && onlyAsksForReview(object.get(field), old.get(field)))
                && !Objects.equals(object.get(field), old.get(field));
    }

    /** Whether the labels differ from the old ones only by a new {@code review=required}. */
    private static boolean onlyAsksForReview(JsonNode labels, JsonNode old) {
        if (!(labels instanceof ObjectNode added)
                || !"required".equals(added.path("review").asString(""))
                || (old != null && old.has("review"))) {
            return false;
        }
        ObjectNode others = added.deepCopy();
        others.remove("review");
        return old == null ? others.isEmpty() : others.equals(old);
    }

    private boolean holds(Principal principal, AdmissionRequest request) {
        return store.get(new ResourceKey("lease", request.plan(), request.id()))
                // a lease of another resourceType may carry a task's id: it is no claim of the task
                .filter(lease ->
                        TASK_TYPE.equals(lease.body().path("resourceType").asString("")))
                .map(lease -> lease.body().get("holder"))
                .filter(JsonNode::isString)
                .map(holder -> principal.id().equals(holder.stringValue()))
                .orElse(false);
    }
}
