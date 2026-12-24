package org.taskplan.server.security;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.taskplan.server.core.ListQuery;
import org.taskplan.server.core.Resource;
import org.taskplan.server.core.ResourceKey;
import org.taskplan.server.core.ResourceStore;
import org.taskplan.server.core.TypeCatalog;
import org.taskplan.server.store.memory.InMemoryResourceStore;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/** The built-in roles created at startup, and what each one allows once compiled (PRD.md, Built-in roles). */
class BuiltinRolesTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final Instant NOW = Instant.parse("2026-12-22T10:00:00Z");

    private final ResourceStore store = new InMemoryResourceStore(Clock.systemUTC());

    private static Principal serviceAccount(String name) {
        return new Principal(Principal.PrincipalKind.SERVICE_ACCOUNT, name, Set.of());
    }

    /** Binds the service account {@code account} to the role {@code role}, in the root plan. */
    private void bind(String account, String role) throws Exception {
        ObjectNode body = (ObjectNode) JSON.readTree("{\"subjects\":[{\"kind\":\"service-account\",\"name\":\""
                + account + "\"}],\"roleRef\":\"" + role + "\"}");
        store.create(new Resource(
                PermissionTable.ROLE_BINDING_TYPE,
                TypeCatalog.ROOT_PLAN,
                "bind-" + account + "-" + role,
                0,
                NOW,
                NOW,
                "test",
                "test",
                Map.of(),
                null,
                body));
    }

    /** Compiles the permission table from the roles and bindings currently in the store. */
    private PermissionTable compile() {
        return PermissionTable.compile(
                store.list(new ListQuery(
                                PermissionTable.ROLE_TYPE, Set.of(TypeCatalog.ROOT_PLAN), false, null, null, 0, null))
                        .items(),
                store.list(new ListQuery(
                                PermissionTable.ROLE_BINDING_TYPE,
                                Set.of(TypeCatalog.ROOT_PLAN),
                                false,
                                null,
                                null,
                                0,
                                null))
                        .items());
    }

    @Test
    void seedCreatesTheBuiltinRolesAndTheBindingsOnce() {
        List<String> created = BuiltinRoles.seed(store, Clock.systemUTC());

        assertThat(created)
                .containsExactly(
                        "admin",
                        "planner",
                        "agent",
                        "runner",
                        "scheduler",
                        "viewer",
                        BuiltinRoles.GARBAGE_COLLECTOR,
                        BuiltinRoles.READY_OPERATOR,
                        BuiltinRoles.DAG_OPERATOR,
                        BuiltinRoles.WEBHOOK_OPERATOR,
                        BuiltinRoles.WORKSPACE_HEALTH_OPERATOR,
                        BuiltinRoles.POOL_OPERATOR,
                        BuiltinRoles.BOOTSTRAP_ADMIN_BINDING,
                        BuiltinRoles.SCHEDULER_BINDING,
                        BuiltinRoles.GARBAGE_COLLECTOR_BINDING,
                        BuiltinRoles.READY_OPERATOR_BINDING,
                        BuiltinRoles.DAG_OPERATOR_BINDING,
                        BuiltinRoles.WEBHOOK_OPERATOR_BINDING,
                        BuiltinRoles.WORKSPACE_HEALTH_OPERATOR_BINDING,
                        BuiltinRoles.POOL_OPERATOR_BINDING);
        for (String role : List.of(
                "admin", "planner", "agent", "runner", "scheduler", "viewer", "garbage-collector", "ready-operator")) {
            Resource stored = store.get(new ResourceKey(PermissionTable.ROLE_TYPE, TypeCatalog.ROOT_PLAN, role))
                    .orElseThrow();
            assertThat(stored.labels()).containsEntry(BuiltinRoles.BUILTIN_LABEL, "true");
        }
        assertThat(BuiltinRoles.seed(store, Clock.systemUTC())).isEmpty();
    }

    @Test
    void seedKeepsAnEditedBuiltinRole() {
        BuiltinRoles.seed(store, Clock.systemUTC());
        ResourceKey key = new ResourceKey(PermissionTable.ROLE_TYPE, TypeCatalog.ROOT_PLAN, "agent");
        Resource agent = store.get(key).orElseThrow();
        ObjectNode edited = agent.body().deepCopy();
        edited.putArray("rules");
        store.update(
                new Resource(
                        agent.type(),
                        agent.plan(),
                        agent.id(),
                        agent.version(),
                        agent.createdTime(),
                        NOW,
                        agent.createdBy(),
                        agent.updatedBy(),
                        agent.labels(),
                        null,
                        edited),
                agent.version());

        BuiltinRoles.seed(store, Clock.systemUTC());

        assertThat(store.get(key).orElseThrow().body().get("rules")).isEmpty();
    }

    @Test
    void bootstrapAdminBindingGrantsAdminToTheBreakGlassUser() {
        BuiltinRoles.seed(store, Clock.systemUTC());
        Authorizer authorizer = new Authorizer(store, Set.of());

        Principal bootstrapAdmin = Principal.user(Authorizer.BREAK_GLASS_ADMIN);
        assertThat(compile().allows(bootstrapAdmin, "api-key", Verb.MANAGE_SECURITY.wire()))
                .isTrue();
        assertThat(authorizer.allowsAllTypes(bootstrapAdmin, Verb.DELETE)).isTrue();
    }

    @Test
    void agentClaimsAndCommentsButCannotSetPrivilegedFieldsOrWriteRoles() throws Exception {
        BuiltinRoles.seed(store, Clock.systemUTC());
        bind("agent-sa", BuiltinRoles.AGENT);
        PermissionTable table = compile();
        Principal agent = serviceAccount("agent-sa");

        assertThat(table.allows(agent, "task", Verb.PATCH.wire())).isTrue();
        assertThat(table.allows(agent, "comment", Verb.CREATE.wire())).isTrue();
        assertThat(table.allows(agent, "comment", Verb.GET.wire())).isTrue();
        assertThat(table.allows(agent, "comment", Verb.LIST.wire())).isTrue();
        assertThat(table.allows(agent, "comment", Verb.PATCH.wire())).isFalse();
        assertThat(table.allows(agent, "comment", Verb.DELETE.wire())).isFalse();
        assertThat(table.allows(agent, "lease", Verb.CREATE.wire())).isTrue();
        assertThat(table.allows(agent, "lease", Verb.GET.wire())).isTrue();
        assertThat(table.allows(agent, "lease", Verb.PATCH.wire())).isTrue();
        assertThat(table.allows(agent, "lease", Verb.DELETE.wire())).isTrue();
        assertThat(table.allows(agent, "lease", Verb.UPDATE.wire())).isFalse();
        assertThat(table.allows(agent, "task", Verb.SET_PRIVILEGED_FIELDS.wire()))
                .isFalse();
        assertThat(table.allows(agent, "role", Verb.CREATE.wire())).isFalse();
        assertThat(table.allows(agent, "task", Verb.DELETE.wire())).isFalse();
    }

    @Test
    void viewerReadsEverythingButNotSecurityResources() throws Exception {
        BuiltinRoles.seed(store, Clock.systemUTC());
        bind("viewer-sa", BuiltinRoles.VIEWER);
        Authorizer authorizer = new Authorizer(store, Set.of());
        Principal viewer = serviceAccount("viewer-sa");

        assertThat(authorizer.allows(viewer, "task", Verb.LIST)).isTrue();
        assertThat(authorizer.allows(viewer, "task", Verb.WATCH)).isTrue();
        assertThat(authorizer.allows(viewer, "task", Verb.CREATE)).isFalse();
        assertThat(authorizer.allows(viewer, "api-key", Verb.GET)).isFalse();
        assertThat(authorizer.allows(viewer, "api-key", Verb.LIST)).isFalse();
        assertThat(authorizer.allows(viewer, "role-binding", Verb.GET)).isFalse();
        assertThat(authorizer.allows(viewer, "role", Verb.WATCH)).isFalse();
    }

    @Test
    void runnerWritesTaskrunsAndWorkspacesAndSchedulerOnlyBinds() throws Exception {
        BuiltinRoles.seed(store, Clock.systemUTC());
        bind("runner-sa", BuiltinRoles.RUNNER);
        bind("scheduler-sa", BuiltinRoles.SCHEDULER);
        PermissionTable table = compile();

        Principal runner = serviceAccount("runner-sa");
        assertThat(table.allows(runner, "taskrun", Verb.CREATE.wire())).isTrue();
        assertThat(table.allows(runner, "workspace", Verb.PATCH.wire())).isTrue();
        assertThat(table.allows(runner, "workspace-pool", Verb.GET.wire())).isTrue();
        assertThat(table.allows(runner, "workspace-pool", Verb.PATCH.wire())).isFalse();
        assertThat(table.allows(runner, "task", Verb.BIND.wire())).isFalse();

        Principal scheduler = serviceAccount("scheduler-sa");
        assertThat(table.allows(scheduler, "task", Verb.BIND.wire())).isTrue();
        assertThat(table.allows(scheduler, "workspace", Verb.LIST.wire())).isTrue();
        // patch on task: for the scheduling labels (pending reason, exhausted) only in practice; the role grants the
        // verb
        assertThat(table.allows(scheduler, "task", Verb.PATCH.wire())).isTrue();
        assertThat(table.allows(scheduler, "taskrun", Verb.LIST.wire())).isTrue();
        assertThat(table.allows(scheduler, "workspace", Verb.CREATE.wire())).isFalse();
        assertThat(table.allows(scheduler, "workspace-pool", Verb.LIST.wire())).isTrue();
        assertThat(table.allows(scheduler, "workspace-pool", Verb.PATCH.wire())).isFalse();
        assertThat(table.allows(scheduler, "lease", Verb.CREATE.wire())).isTrue();
        assertThat(table.allows(scheduler, "comment", Verb.CREATE.wire())).isTrue();
        assertThat(table.allows(scheduler, "comment", Verb.PATCH.wire())).isFalse();
        // the in-process operator is bound to the role
        assertThat(table.allows(Principal.system(BuiltinRoles.SCHEDULER), "task", Verb.BIND.wire()))
                .isTrue();
    }

    @Test
    void plannerSetsPrivilegedFieldsButCannotManageSecurity() throws Exception {
        BuiltinRoles.seed(store, Clock.systemUTC());
        bind("planner-sa", BuiltinRoles.PLANNER);
        PermissionTable table = compile();
        Principal planner = serviceAccount("planner-sa");

        assertThat(table.allows(planner, "task", Verb.SET_PRIVILEGED_FIELDS.wire()))
                .isTrue();
        assertThat(table.allows(planner, "comment", Verb.DELETE.wire())).isTrue();
        assertThat(table.allows(planner, "role", Verb.GET.wire())).isFalse();
    }
}
