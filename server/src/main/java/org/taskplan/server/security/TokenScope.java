package org.taskplan.server.security;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.taskplan.server.security.PermissionTable.Rule;
import tools.jackson.databind.JsonNode;

/**
 * The narrowing a scoped token carries (PRD.md, Identity; PRD-technical.md, Security): the rules the token may use, and the
 * constraints that pin it to a plan, a task or a pool. A request by a scoped principal is allowed only when the scope admits
 * it and the subject's own bindings allow it too, so a token never exceeds the rights of the account it was issued to, and
 * revoking a binding takes effect at once.
 *
 * <p>Constraints are the keys {@link #PLAN}, {@link #TASK} and {@link #POOL}. Each one that is set must hold for the resource:
 * <ul>
 *   <li>{@code plan}: the resource lives in that plan (root-plan types are out of reach);</li>
 *   <li>{@code task}: the type {@code task} with that id, or a {@code comment} whose {@code task} field names it. Other types
 *       are refused;</li>
 *   <li>{@code pool}: the type {@code workspace-pool} with that id, or any type whose {@code pool} field names it. Other types
 *       without that field are refused.</li>
 * </ul>
 * A constraint never admits a type it does not name, so an unknown type is refused by default.
 *
 * @param tokenId the {@code jti} of the token
 * @param rules the rules the token may use; a request needs one rule that grants it
 * @param constraints the constraint keys and values; empty when the token is not pinned
 */
public record TokenScope(String tokenId, List<Rule> rules, Map<String, String> constraints) {

    /** The constraint naming a plan. */
    public static final String PLAN = "plan";

    /** The constraint naming a task. */
    public static final String TASK = "task";

    /** The constraint naming a pool. */
    public static final String POOL = "pool";

    /** The constraint keys a token may carry. */
    public static final java.util.Set<String> CONSTRAINT_KEYS = java.util.Set.of(PLAN, TASK, POOL);

    private static final String TASK_TYPE = "task";
    private static final String COMMENT_TYPE = "comment";
    private static final String POOL_TYPE = "workspace-pool";

    public TokenScope {
        Objects.requireNonNull(tokenId, "tokenId");
        rules = List.copyOf(rules);
        constraints = Map.copyOf(constraints);
    }

    /** Whether the token is pinned by at least one constraint. */
    public boolean hasConstraints() {
        return !constraints.isEmpty();
    }

    /** Whether one of the token's rules grants {@code verb} on {@code type}; wildcards in the rule match as usual. */
    public boolean grants(String type, String verb) {
        return rules.stream().anyMatch(rule -> rule.grants(type, verb));
    }

    /** Whether one of the token's rules grants {@code verb} on every type, which needs the wildcard type. */
    public boolean grantsAllTypes(String verb) {
        return rules.stream()
                .anyMatch(rule -> rule.types().contains(Verb.WILDCARD) && rule.grants(Verb.WILDCARD, verb));
    }

    /**
     * Whether the constraints admit a resource of {@code type} in {@code plan} with {@code id} and {@code body}.
     *
     * @param id the id of the resource, or null when it is not known yet (a create)
     * @param body the body of the resource, or null when there is none
     * @param complete whether {@code body} is the whole resource, so a constrained field it lacks is a refusal; a partial
     *     body (a merge patch) may leave the field out, the stored value then stays as it was
     */
    public boolean admits(String type, String plan, String id, JsonNode body, boolean complete) {
        if (!constraints.containsKey(PLAN) && !constraints.containsKey(TASK) && !constraints.containsKey(POOL)) {
            return true;
        }
        if (constraints.containsKey(PLAN) && !constraints.get(PLAN).equals(plan)) {
            return false;
        }
        if (constraints.containsKey(TASK) && !admitsTask(type, id, body, complete)) {
            return false;
        }
        return !constraints.containsKey(POOL) || admitsPool(type, id, body, complete);
    }

    private boolean admitsTask(String type, String id, JsonNode body, boolean complete) {
        String task = constraints.get(TASK);
        if (TASK_TYPE.equals(type)) {
            return task.equals(id);
        }
        return COMMENT_TYPE.equals(type) && field(body, "task", task, complete);
    }

    private boolean admitsPool(String type, String id, JsonNode body, boolean complete) {
        String pool = constraints.get(POOL);
        if (POOL_TYPE.equals(type)) {
            return pool.equals(id);
        }
        return field(body, "pool", pool, complete);
    }

    /** A constrained field of a body: it must hold the expected value, and may be absent only in a partial body. */
    private static boolean field(JsonNode body, String name, String expected, boolean complete) {
        if (body == null) {
            return false;
        }
        JsonNode value = body.get(name);
        if (value == null) {
            return !complete;
        }
        return value.isString() && expected.equals(value.stringValue());
    }
}
