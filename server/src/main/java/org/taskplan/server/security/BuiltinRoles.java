package org.taskplan.server.security;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.taskplan.server.core.BuiltinDefinitions;
import org.taskplan.server.core.Resource;
import org.taskplan.server.core.ResourceStore;
import org.taskplan.server.core.TypeCatalog;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * The built-in roles and the bootstrap admin binding (PRD.md, Built-in roles), written at startup. Each is a
 * {@code role} or {@code role-binding} resource in the root plan with the label {@code builtin=true}.
 *
 * <p>An operator may edit a built-in role, and the next start keeps the edit; unedited ones follow the rules of the running
 * release ({@link BuiltinDefinitions}), and deleted ones are created again. Only the bootstrap admin (the break-glass principal {@code user:admin})
 * is bound to {@code admin}, so a deployment keeps an administrator when every other binding is deleted.
 *
 * <p>Types are named as PRD.md names them. {@code viewer} grants the wildcard type; the {@link Authorizer} keeps it away
 * from the security types, which need {@link Verb#MANAGE_SECURITY} for every verb, reads included.
 */
public final class BuiltinRoles {

    /** Label set on every built-in resource. */
    public static final String BUILTIN_LABEL = "builtin";

    /** Name of the role-binding that grants the bootstrap admin the {@code admin} role. */
    public static final String BOOTSTRAP_ADMIN_BINDING = "bootstrap-admin";

    public static final String ADMIN = "admin";
    public static final String PLANNER = "planner";
    public static final String AGENT = "agent";
    public static final String RUNNER = "runner";
    public static final String SCHEDULER = "scheduler";
    public static final String VIEWER = "viewer";

    /** Id of the binding that gives the scheduler's system principal {@code system:scheduler} its role. */
    public static final String SCHEDULER_BINDING = "scheduler-binding";

    /** Role of the built-in garbage collector's system principal (PRD.md, Garbage collection). */
    public static final String GARBAGE_COLLECTOR = "garbage-collector";

    /** Id of the binding that gives the garbage collector's system principal its role. */
    public static final String GARBAGE_COLLECTOR_BINDING = "garbage-collector-binding";

    /** Role of the built-in ready-label operator's system principal (PRD.md, Ready). */
    public static final String READY_OPERATOR = "ready-operator";

    /** Id of the binding that gives the ready-label operator's system principal its role. */
    public static final String READY_OPERATOR_BINDING = "ready-operator-binding";

    /**
     * Role of the built-in DAG validator's system principal {@code system:dag} (PRD.md, Built-in operators). The principal is
     * the author of the comments that explain a {@code dagError}.
     */
    public static final String DAG_OPERATOR = "dag";

    /** Id of the binding that gives the DAG validator's system principal its role. */
    public static final String DAG_OPERATOR_BINDING = "dag-binding";

    /**
     * Role of the built-in webhook dispatcher's system principal {@code system:webhook} (PRD.md, D13). It reads every type it
     * delivers, patches the status (cursor, failures) and the active flag of subscriptions, and leads through a lease.
     */
    public static final String WEBHOOK_OPERATOR = "webhook";

    /** Id of the binding that gives the webhook dispatcher's system principal its role. */
    public static final String WEBHOOK_OPERATOR_BINDING = "webhook-binding";

    /** Role of the built-in workspace health operator's system principal {@code system:workspace-health}. */
    public static final String WORKSPACE_HEALTH_OPERATOR = "workspace-health";

    /** Id of the binding that gives the workspace health operator's system principal its role. */
    public static final String WORKSPACE_HEALTH_OPERATOR_BINDING = "workspace-health-binding";

    /** Role of the built-in pool operator's system principal {@code system:pool} (PRD.md, Pool operator). */
    public static final String POOL_OPERATOR = "pool-operator";

    /** Id of the binding that gives the pool operator's system principal its role. */
    public static final String POOL_OPERATOR_BINDING = "pool-operator-binding";

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private static final String[] READ = {"get", "list", "watch"};
    private static final String[] WRITE = {"create", "update", "patch", "delete"};

    /** The rules of each built-in role, as the JSON array stored in the role's {@code rules} field. */
    private static final Map<String, String> ROLE_RULES = new LinkedHashMap<>();

    static {
        ROLE_RULES.put(ADMIN, rules(rule(new String[] {"*"}, new String[] {"*"})));
        ROLE_RULES.put(PLANNER, rules(rule(new String[] {"plan", "task", "comment"}, concat(READ, WRITE, new String[] {
            "set-privileged-fields"
        }))));
        ROLE_RULES.put(
                AGENT,
                rules(
                        rule(new String[] {"task"}, new String[] {"get", "list", "watch", "patch"}),
                        // show and get_task read the comments and the lease; claim --renew patches the lease, which
                        // lease-holder-check limits to its holder
                        rule(new String[] {"comment"}, concat(READ, new String[] {"create"})),
                        rule(new String[] {"lease"}, concat(READ, new String[] {"create", "patch", "delete"}))));
        ROLE_RULES.put(
                RUNNER,
                rules(
                        rule(new String[] {"task"}, new String[] {"get", "list", "watch", "patch"}),
                        rule(new String[] {"taskrun", "workspace", "lease"}, concat(READ, WRITE)),
                        // the work it keeps from a workspace before cleaning it; artifacts are never changed
                        rule(new String[] {"artifact"}, new String[] {"get", "list", "watch", "create"}),
                        // comments on behalf of the agent of one of its taskruns (Taskplan-As)
                        rule(new String[] {"comment"}, new String[] {"create", "impersonate"}),
                        // a runner takes its workspace template from its pool
                        rule(new String[] {"workspace-pool"}, READ)));
        // The pool modes are read from the pools; binding and the scheduling labels are a patch of tasks; an exhausted
        // task gets a comment as system:scheduler; the leader lease of the operator is a lease.
        ROLE_RULES.put(
                SCHEDULER,
                rules(
                        rule(new String[] {"task", "workspace", "workspace-pool", "taskrun"}, READ),
                        rule(new String[] {"task"}, new String[] {"bind", "patch"}),
                        rule(new String[] {"comment"}, new String[] {"create"}),
                        rule(
                                new String[] {"lease"},
                                new String[] {"get", "list", "watch", "create", "patch", "delete", "lead-operator"})));
        ROLE_RULES.put(VIEWER, rules(rule(new String[] {"*"}, READ)));
        // Dependents of any type are patched (orphans) and deleted (background propagation); no create.
        ROLE_RULES.put(
                GARBAGE_COLLECTOR,
                rules(rule(new String[] {"*"}, new String[] {"get", "list", "watch", "patch", "delete"})));
        // The ready label is a merge-patch of tasks; the leader lease of the operator is a lease.
        ROLE_RULES.put(
                READY_OPERATOR,
                rules(
                        rule(new String[] {"task"}, new String[] {"get", "list", "watch", "patch"}),
                        rule(new String[] {"lease"}, new String[] {"get", "list", "watch", "create", "patch", "delete"
                        })));
        // The DAG labels are a merge-patch of tasks, its comments are created as system:dag; its leader lease is a
        // lease.
        ROLE_RULES.put(
                DAG_OPERATOR,
                rules(
                        rule(new String[] {"task"}, new String[] {"get", "list", "watch", "patch"}),
                        rule(new String[] {"comment"}, new String[] {"create"}),
                        rule(new String[] {"lease"}, new String[] {"get", "list", "watch", "create", "patch", "delete"
                        })));
        // The dispatcher watches the types of each subscription, and patches the cursor and active flag of
        // subscriptions.
        ROLE_RULES.put(
                WEBHOOK_OPERATOR,
                rules(
                        rule(new String[] {"*"}, READ),
                        rule(new String[] {"webhook-subscription"}, new String[] {"patch"}),
                        rule(new String[] {"lease"}, new String[] {"get", "list", "watch", "create", "patch", "delete"
                        })));
        // A broken workspace is patched with its taskruns and tasks; unbinding a task needs bind, and its claim is
        // deleted.
        ROLE_RULES.put(
                WORKSPACE_HEALTH_OPERATOR,
                rules(
                        rule(new String[] {"workspace", "taskrun"}, new String[] {"get", "list", "watch", "patch"}),
                        rule(new String[] {"task"}, new String[] {"get", "list", "watch", "patch", "bind"}),
                        rule(new String[] {"lease"}, new String[] {"get", "list", "watch", "create", "patch", "delete"
                        })));
        // Workspaces are created, drained (patch) and deleted (with their leases); the demand is read from the tasks.
        ROLE_RULES.put(
                POOL_OPERATOR,
                rules(
                        rule(new String[] {"workspace-pool", "task"}, READ),
                        rule(new String[] {"workspace"}, concat(READ, new String[] {"create", "patch", "delete"})),
                        rule(new String[] {"lease"}, new String[] {"get", "list", "watch", "create", "patch", "delete"
                        })));
    }

    private BuiltinRoles() {}

    /**
     * Creates the built-in roles and bindings that are missing and upgrades the unedited older ones.
     *
     * @return the ids of the resources created, roles first
     */
    public static List<String> seed(ResourceStore store, Clock clock) {
        Instant now = clock.instant();
        List<String> created = new ArrayList<>();
        for (Map.Entry<String, String> role : ROLE_RULES.entrySet()) {
            ObjectNode body = JSON.createObjectNode();
            body.set("rules", JSON.readTree(role.getValue()));
            if (createIfMissing(store, PermissionTable.ROLE_TYPE, role.getKey(), body, now)) {
                created.add(role.getKey());
            }
        }
        ObjectNode binding = JSON.createObjectNode();
        binding.set(
                "subjects",
                JSON.createArrayNode()
                        .add(JSON.createObjectNode().put("kind", "user").put("name", Authorizer.BREAK_GLASS_ADMIN)));
        binding.put("roleRef", ADMIN);
        if (createIfMissing(store, PermissionTable.ROLE_BINDING_TYPE, BOOTSTRAP_ADMIN_BINDING, binding, now)) {
            created.add(BOOTSTRAP_ADMIN_BINDING);
        }
        ObjectNode schedulerBinding = JSON.createObjectNode();
        schedulerBinding.set(
                "subjects",
                JSON.createArrayNode()
                        .add(JSON.createObjectNode()
                                .put("kind", Principal.PrincipalKind.SYSTEM.prefix())
                                .put("name", SCHEDULER)));
        schedulerBinding.put("roleRef", SCHEDULER);
        if (createIfMissing(store, PermissionTable.ROLE_BINDING_TYPE, SCHEDULER_BINDING, schedulerBinding, now)) {
            created.add(SCHEDULER_BINDING);
        }
        ObjectNode gcBinding = JSON.createObjectNode();
        gcBinding.set(
                "subjects",
                JSON.createArrayNode()
                        .add(JSON.createObjectNode()
                                .put("kind", Principal.PrincipalKind.SYSTEM.prefix())
                                .put("name", GARBAGE_COLLECTOR)));
        gcBinding.put("roleRef", GARBAGE_COLLECTOR);
        if (createIfMissing(store, PermissionTable.ROLE_BINDING_TYPE, GARBAGE_COLLECTOR_BINDING, gcBinding, now)) {
            created.add(GARBAGE_COLLECTOR_BINDING);
        }
        ObjectNode readyBinding = JSON.createObjectNode();
        readyBinding.set(
                "subjects",
                JSON.createArrayNode()
                        .add(JSON.createObjectNode()
                                .put("kind", Principal.PrincipalKind.SYSTEM.prefix())
                                .put("name", READY_OPERATOR)));
        readyBinding.put("roleRef", READY_OPERATOR);
        if (createIfMissing(store, PermissionTable.ROLE_BINDING_TYPE, READY_OPERATOR_BINDING, readyBinding, now)) {
            created.add(READY_OPERATOR_BINDING);
        }
        ObjectNode dagBinding = JSON.createObjectNode();
        dagBinding.set(
                "subjects",
                JSON.createArrayNode()
                        .add(JSON.createObjectNode()
                                .put("kind", Principal.PrincipalKind.SYSTEM.prefix())
                                .put("name", DAG_OPERATOR)));
        dagBinding.put("roleRef", DAG_OPERATOR);
        if (createIfMissing(store, PermissionTable.ROLE_BINDING_TYPE, DAG_OPERATOR_BINDING, dagBinding, now)) {
            created.add(DAG_OPERATOR_BINDING);
        }
        ObjectNode webhookBinding = JSON.createObjectNode();
        webhookBinding.set(
                "subjects",
                JSON.createArrayNode()
                        .add(JSON.createObjectNode()
                                .put("kind", Principal.PrincipalKind.SYSTEM.prefix())
                                .put("name", WEBHOOK_OPERATOR)));
        webhookBinding.put("roleRef", WEBHOOK_OPERATOR);
        if (createIfMissing(store, PermissionTable.ROLE_BINDING_TYPE, WEBHOOK_OPERATOR_BINDING, webhookBinding, now)) {
            created.add(WEBHOOK_OPERATOR_BINDING);
        }
        ObjectNode healthBinding = JSON.createObjectNode();
        healthBinding.set(
                "subjects",
                JSON.createArrayNode()
                        .add(JSON.createObjectNode()
                                .put("kind", Principal.PrincipalKind.SYSTEM.prefix())
                                .put("name", WORKSPACE_HEALTH_OPERATOR)));
        healthBinding.put("roleRef", WORKSPACE_HEALTH_OPERATOR);
        if (createIfMissing(
                store, PermissionTable.ROLE_BINDING_TYPE, WORKSPACE_HEALTH_OPERATOR_BINDING, healthBinding, now)) {
            created.add(WORKSPACE_HEALTH_OPERATOR_BINDING);
        }
        ObjectNode poolBinding = JSON.createObjectNode();
        poolBinding.set(
                "subjects",
                JSON.createArrayNode()
                        .add(JSON.createObjectNode()
                                .put("kind", Principal.PrincipalKind.SYSTEM.prefix())
                                .put("name", POOL_OPERATOR)));
        poolBinding.put("roleRef", POOL_OPERATOR);
        if (createIfMissing(store, PermissionTable.ROLE_BINDING_TYPE, POOL_OPERATOR_BINDING, poolBinding, now)) {
            created.add(POOL_OPERATOR_BINDING);
        }
        return created;
    }

    /** Creates the resource, or upgrades an unedited older one; true when it was created. */
    private static boolean createIfMissing(ResourceStore store, String type, String id, ObjectNode body, Instant now) {
        return BuiltinDefinitions.createOrUpgrade(
                store,
                new Resource(
                        type,
                        TypeCatalog.ROOT_PLAN,
                        id,
                        0,
                        now,
                        now,
                        BuiltinDefinitions.SERVER,
                        BuiltinDefinitions.SERVER,
                        Map.of(BUILTIN_LABEL, "true"),
                        null,
                        body));
    }

    private static String rule(String[] types, String[] verbs) {
        return "{\"types\":" + quoted(types) + ",\"verbs\":" + quoted(verbs) + "}";
    }

    private static String rules(String... rules) {
        return "[" + String.join(",", rules) + "]";
    }

    private static String quoted(String[] values) {
        StringBuilder out = new StringBuilder("[");
        for (int i = 0; i < values.length; i++) {
            if (i > 0) {
                out.append(',');
            }
            out.append('"').append(values[i]).append('"');
        }
        return out.append(']').toString();
    }

    private static String[] concat(String[]... parts) {
        return Arrays.stream(parts).flatMap(Arrays::stream).toArray(String[]::new);
    }
}
