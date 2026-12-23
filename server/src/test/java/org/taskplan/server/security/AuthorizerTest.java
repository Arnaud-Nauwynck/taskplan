package org.taskplan.server.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Clock;
import java.time.Instant;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.springframework.security.core.context.SecurityContextHolder;
import org.taskplan.server.core.ApiExceptions.ForbiddenException;
import org.taskplan.server.core.Resource;
import org.taskplan.server.core.ResourceKey;
import org.taskplan.server.core.ResourceStore;
import org.taskplan.server.core.TypeCatalog;
import org.taskplan.server.store.memory.InMemoryResourceStore;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/** Roles, bindings and the decisions of the {@link Authorizer} over an in-memory store (PRD.md, Roles and role bindings). */
class AuthorizerTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final Instant NOW = Instant.parse("2026-12-22T10:00:00Z");
    private static final Principal ADMIN = Principal.user("admin");
    private static final Principal AGENT = new Principal(Principal.PrincipalKind.SERVICE_ACCOUNT, "agent", Set.of());

    private final ResourceStore store = new InMemoryResourceStore(Clock.systemUTC());

    private static Resource stored(String type, String id, String json) {
        try {
            ObjectNode body = (ObjectNode) JSON.readTree(json);
            return new Resource(type, TypeCatalog.ROOT_PLAN, id, 0, NOW, NOW, "test", "test", Map.of(), null, body);
        } catch (Exception e) {
            throw new IllegalArgumentException(e);
        }
    }

    private void role(String id, String json) {
        store.create(stored(PermissionTable.ROLE_TYPE, id, json));
    }

    private void binding(String id, String json) {
        store.create(stored(PermissionTable.ROLE_BINDING_TYPE, id, json));
    }

    private static Principal group(String name, String... groups) {
        return new Principal(Principal.PrincipalKind.USER, name, Set.of(groups));
    }

    private static boolean allows(PermissionTable table, Principal principal, String type, String verb) {
        return table.allows(principal, type, verb);
    }

    @Test
    void defaultDenyWhenNothingIsBound() {
        Authorizer authorizer = new Authorizer(store, Set.of());
        assertThat(authorizer.allows(AGENT, "task", Verb.GET)).isFalse();
        assertThat(authorizer.effectiveRules(AGENT)).isEmpty();
    }

    @Test
    void bindingGrantsTheRuleVerbsOnTheRuleTypesOnly() {
        role("reader", "{\"rules\":[{\"types\":[\"task\"],\"verbs\":[\"get\",\"list\"]}]}");
        binding(
                "agent-reads",
                "{\"subjects\":[{\"kind\":\"service-account\",\"name\":\"agent\"}],\"roleRef\":\"reader\"}");
        Authorizer authorizer = new Authorizer(store, Set.of());

        assertThat(authorizer.allows(AGENT, "task", Verb.GET)).isTrue();
        assertThat(authorizer.allows(AGENT, "task", Verb.LIST)).isTrue();
        assertThat(authorizer.allows(AGENT, "task", Verb.CREATE)).isFalse();
        assertThat(authorizer.allows(AGENT, "comment", Verb.GET)).isFalse();
        assertThat(authorizer.allows(ADMIN, "task", Verb.GET)).isFalse();
    }

    @Test
    void wildcardsMatchEveryTypeAndVerb() {
        role("everything", "{\"rules\":[{\"types\":[\"*\"],\"verbs\":[\"*\"]}]}");
        binding(
                "agent-all",
                "{\"subjects\":[{\"kind\":\"service-account\",\"name\":\"agent\"}],\"roleRef\":\"everything\"}");
        PermissionTable table = new Authorizer(store, Set.of()).table();

        assertThat(allows(table, AGENT, "anything", "manage-security")).isTrue();
        assertThat(allows(table, AGENT, "task", "set-privileged-fields")).isTrue();
        assertThat(table.allowsAllTypes(AGENT, "delete")).isTrue();
    }

    @Test
    void specialVerbsAreGrantedOnlyWhenNamed() {
        role("planner", "{\"rules\":[{\"types\":[\"task\"],\"verbs\":[\"patch\"]}]}");
        binding(
                "agent-patch",
                "{\"subjects\":[{\"kind\":\"service-account\",\"name\":\"agent\"}],\"roleRef\":\"planner\"}");
        PermissionTable table = new Authorizer(store, Set.of()).table();

        assertThat(allows(table, AGENT, "task", "patch")).isTrue();
        assertThat(allows(table, AGENT, "task", "set-privileged-fields")).isFalse();
        assertThat(allows(table, AGENT, "task", "bind")).isFalse();
        assertThat(allows(table, AGENT, "task", "manage-security")).isFalse();
    }

    @Test
    void groupSubjectMatchesPrincipalsOfTheGroupOnly() {
        role("team", "{\"rules\":[{\"types\":[\"task\"],\"verbs\":[\"get\"]}]}");
        binding("team-binding", "{\"subjects\":[{\"kind\":\"group\",\"name\":\"ops\"}],\"roleRef\":\"team\"}");
        PermissionTable table = new Authorizer(store, Set.of()).table();

        assertThat(allows(table, group("alice", "ops"), "task", "get")).isTrue();
        assertThat(allows(table, group("bob", "dev"), "task", "get")).isFalse();
    }

    @Test
    void userSubjectDoesNotMatchAServiceAccountOfTheSameName() {
        role("reader", "{\"rules\":[{\"types\":[\"task\"],\"verbs\":[\"get\"]}]}");
        binding("user-binding", "{\"subjects\":[{\"kind\":\"user\",\"name\":\"agent\"}],\"roleRef\":\"reader\"}");
        PermissionTable table = new Authorizer(store, Set.of()).table();

        assertThat(allows(table, AGENT, "task", "get")).isFalse();
        assertThat(allows(table, Principal.user("agent"), "task", "get")).isTrue();
    }

    @Test
    void bindingToAMissingRoleGrantsNothing() {
        binding("dangling", "{\"subjects\":[{\"kind\":\"service-account\",\"name\":\"agent\"}],\"roleRef\":\"gone\"}");
        assertThat(new Authorizer(store, Set.of()).allows(AGENT, "task", Verb.GET))
                .isFalse();
    }

    @Test
    void malformedRoleGrantsNothing() {
        role("broken", "{\"rules\":[{\"types\":[\"task\"]}]}");
        binding(
                "broken-binding",
                "{\"subjects\":[{\"kind\":\"service-account\",\"name\":\"agent\"}],\"roleRef\":\"broken\"}");
        assertThat(new Authorizer(store, Set.of()).allows(AGENT, "task", Verb.GET))
                .isFalse();
    }

    @Test
    void changesToRolesAndBindingsTakeEffectOnTheNextDecision() {
        Authorizer authorizer = new Authorizer(store, Set.of());
        assertThat(authorizer.allows(AGENT, "task", Verb.GET)).isFalse();

        role("reader", "{\"rules\":[{\"types\":[\"task\"],\"verbs\":[\"get\"]}]}");
        binding(
                "agent-reads",
                "{\"subjects\":[{\"kind\":\"service-account\",\"name\":\"agent\"}],\"roleRef\":\"reader\"}");
        assertThat(authorizer.allows(AGENT, "task", Verb.GET)).isTrue();

        store.delete(new ResourceKey(PermissionTable.ROLE_BINDING_TYPE, TypeCatalog.ROOT_PLAN, "agent-reads"), null);
        assertThat(authorizer.allows(AGENT, "task", Verb.GET)).isFalse();
    }

    @Test
    void breakGlassAdminPassesWithAllBindingsDeleted() {
        Authorizer authorizer = new Authorizer(store, Set.of(ADMIN));
        assertThat(authorizer.allows(ADMIN, "role-binding", Verb.MANAGE_SECURITY))
                .isTrue();
        assertThat(authorizer.effectiveRules(ADMIN)).hasSize(1);
        assertThat(authorizer.isBreakGlass(ADMIN)).isTrue();
        assertThat(authorizer.isBreakGlass(AGENT)).isFalse();
    }

    @Test
    void writesToSecurityTypesNeedManageSecurityOnTop() {
        role("editor", "{\"rules\":[{\"types\":[\"role\",\"task\"],\"verbs\":[\"create\"]}]}");
        binding(
                "editor-binding",
                "{\"subjects\":[{\"kind\":\"service-account\",\"name\":\"agent\"}],\"roleRef\":\"editor\"}");
        Authorizer authorizer = new Authorizer(store, Set.of());

        SecurityContextHolder.getContext().setAuthentication(new PrincipalAuthentication(AGENT));
        try {
            authorizer.checkWrite("task", Verb.CREATE); // plain write: create is enough
            assertThatThrownBy(() -> authorizer.checkWrite("role", Verb.CREATE))
                    .isInstanceOf(ForbiddenException.class)
                    .hasMessageContaining("manage-security");
        } finally {
            SecurityContextHolder.clearContext();
        }
        assertThat(Authorizer.SECURITY_TYPES)
                .contains("role", "role-binding", "service-account", "api-key", "admission-hook");
    }

    @Test
    void watchableKeepsOnlyTheTypesThePrincipalMayWatch() {
        role("watcher", "{\"rules\":[{\"types\":[\"task\"],\"verbs\":[\"watch\"]}]}");
        binding(
                "watch-binding",
                "{\"subjects\":[{\"kind\":\"service-account\",\"name\":\"agent\"}],\"roleRef\":\"watcher\"}");
        Authorizer authorizer = new Authorizer(store, Set.of());

        assertThat(authorizer.watchable(AGENT, Set.of("task", "comment"))).containsExactly("task");
        assertThat(authorizer.watchable(AGENT, Set.of("comment"))).isEmpty();
        assertThat(authorizer.watchable(null, Set.of("comment"))).containsExactly("comment");
    }

    @Test
    void explicitCheckThrowsForbiddenForAPrincipalWithoutTheVerb() {
        Authorizer authorizer = new Authorizer(store, Set.of());
        assertThatThrownBy(() -> authorizer.check(AGENT, "task", Verb.GET)).isInstanceOf(ForbiddenException.class);
        authorizer.check(null, "task", Verb.GET); // in-process calls are not checked
    }

    @Test
    void verbsUseTheirWireNames() {
        assertThat(Verb.fromWire("set-privileged-fields")).contains(Verb.SET_PRIVILEGED_FIELDS);
        assertThat(Verb.isKnown("*")).isTrue();
        assertThat(Verb.fromWire("impersonate")).contains(Verb.IMPERSONATE);
        assertThat(Verb.isKnown("sudo")).isFalse();
        assertThat(Verb.CREATE.isWrite()).isTrue();
        assertThat(Verb.WATCH.isWrite()).isFalse();
    }
}
