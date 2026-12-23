package org.taskplan.server.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.taskplan.server.core.ApiExceptions.ForbiddenException;
import org.taskplan.server.core.ApiExceptions.InvalidException;
import org.taskplan.server.core.Resource;
import org.taskplan.server.core.ResourceStore;
import org.taskplan.server.core.TypeCatalog;
import org.taskplan.server.store.memory.InMemoryResourceStore;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/** Scoped tokens: issuing bounded by the issuer, verification, expiry, constraints, and key rotation. */
class ScopedTokensTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final Instant NOW = Instant.parse("2026-12-22T10:00:00Z");
    private static final Principal ADMIN = Principal.user("admin");
    private static final Principal AGENT = new Principal(Principal.PrincipalKind.SERVICE_ACCOUNT, "agent", Set.of());

    @TempDir
    Path dir;

    private ResourceStore store;
    private Authorizer authorizer;
    private TokenSigner signer;
    private ScopedTokens tokens;

    private static Resource stored(String type, String id, String json) {
        try {
            ObjectNode body = (ObjectNode) JSON.readTree(json);
            return new Resource(type, TypeCatalog.ROOT_PLAN, id, 0, NOW, NOW, "test", "test", Map.of(), null, body);
        } catch (Exception e) {
            throw new IllegalArgumentException(e);
        }
    }

    @BeforeEach
    void setUp() throws IOException {
        store = new InMemoryResourceStore(Clock.systemUTC());
        // the agent may only read and list tasks
        store.create(stored(
                PermissionTable.ROLE_TYPE,
                "reader",
                "{\"rules\":[{\"types\":[\"task\"],\"verbs\":[\"get\",\"list\"]}]}"));
        store.create(stored("service-account", "agent", "{}"));
        store.create(stored(
                PermissionTable.ROLE_BINDING_TYPE,
                "agent-reads",
                "{\"subjects\":[{\"kind\":\"service-account\",\"name\":\"agent\"}],\"roleRef\":\"reader\"}"));
        authorizer = new Authorizer(store, Set.of(ADMIN));
        signer = TokenSigner.open(dir.resolve("token-signing-keys.jwks"));
        tokens = new ScopedTokens(signer, store, authorizer, Clock.fixed(NOW, ZoneOffset.UTC));
    }

    private static ScopedTokens.Request parse(String json) {
        return ScopedTokens.parseRequest(JSON.readTree(json));
    }

    private String issue(Principal caller, Instant callerExpires, String json) {
        return tokens.issue(caller, callerExpires, parse(json)).token();
    }

    private Principal resolve(String token) {
        return tokens.resolve(token).orElseThrow().principal();
    }

    @Test
    void issuedTokenCannotExceedTheRightsOfItsIssuer() {
        assertThatThrownBy(() ->
                        tokens.issue(AGENT, null, parse("{\"rules\":[{\"types\":[\"task\"],\"verbs\":[\"create\"]}]}")))
                .isInstanceOf(ForbiddenException.class);
        assertThatThrownBy(
                        () -> tokens.issue(AGENT, null, parse("{\"rules\":[{\"types\":[\"*\"],\"verbs\":[\"get\"]}]}")))
                .isInstanceOf(ForbiddenException.class);
    }

    @Test
    void narrowedTokenUsesOnlyTheRequestedRules() {
        Principal principal = resolve(issue(AGENT, null, "{\"rules\":[{\"types\":[\"task\"],\"verbs\":[\"get\"]}]}"));

        assertThat(authorizer.allows(principal, "task", Verb.GET)).isTrue();
        assertThat(authorizer.allows(principal, "task", Verb.LIST)).isFalse();
        assertThat(authorizer.allows(principal, "comment", Verb.GET)).isFalse();
    }

    @Test
    void tokenWithoutRulesInheritsTheRulesOfItsIssuer() {
        Principal principal = resolve(issue(AGENT, null, "{}"));

        assertThat(authorizer.allows(principal, "task", Verb.LIST)).isTrue();
        assertThat(authorizer.allows(principal, "task", Verb.CREATE)).isFalse();
    }

    @Test
    void expiredTokenIsRejected() {
        String token = issue(AGENT, null, "{\"expiresInSeconds\":60}");
        ScopedTokens later =
                new ScopedTokens(signer, store, authorizer, Clock.fixed(NOW.plusSeconds(120), ZoneOffset.UTC));

        assertThat(tokens.resolve(token)).isPresent();
        assertThat(later.resolve(token)).isEmpty();
    }

    @Test
    void tokenEndsNoLaterThanTheCredentialOfItsIssuer() {
        Instant callerEnd = NOW.plusSeconds(30);

        ScopedTokens.Issued issued = tokens.issue(AGENT, callerEnd, parse("{\"expiresInSeconds\":600}"));

        assertThat(issued.expires()).isEqualTo(callerEnd);
    }

    @Test
    void tamperedTokenIsRejected() {
        String token = issue(AGENT, null, "{\"expiresInSeconds\":600}");
        String[] parts = token.split("\\.");
        String forgedClaims = "{\"iss\":\"taskplan\",\"sub\":\"user:admin\",\"jti\":\"forged\",\"exp\":"
                + NOW.plusSeconds(600).getEpochSecond() + ",\"rules\":\"[]\"}";
        String forged = parts[0] + "."
                + Base64.getUrlEncoder().withoutPadding().encodeToString(forgedClaims.getBytes(StandardCharsets.UTF_8))
                + "." + parts[2];

        assertThat(tokens.resolve(forged)).isEmpty();
    }

    @Test
    void taskScopedTokenTouchesOnlyItsTask() {
        Principal token = resolve(issue(ADMIN, null, "{\"constraints\":{\"task\":\"t1\"}}"));

        Principals.runAs(token, () -> {
            authorizer.checkResource("task", Verb.PATCH, "p1", "t1", JSON.createObjectNode(), false);
            return null;
        });
        assertThatThrownBy(() -> Principals.runAs(token, () -> {
                    authorizer.checkResource("task", Verb.PATCH, "p1", "t2", JSON.createObjectNode(), false);
                    return null;
                }))
                .isInstanceOf(ForbiddenException.class);
        assertThatThrownBy(() -> Principals.runAs(token, () -> {
                    authorizer.checkResource(
                            "comment",
                            Verb.CREATE,
                            "p1",
                            null,
                            JSON.readTree("{\"task\":\"t2\",\"body\":\"x\"}"),
                            true);
                    return null;
                }))
                .isInstanceOf(ForbiddenException.class);
        Principals.runAs(token, () -> {
            authorizer.checkResource(
                    "comment", Verb.CREATE, "p1", null, JSON.readTree("{\"task\":\"t1\",\"body\":\"x\"}"), true);
            return null;
        });
        assertThatThrownBy(() -> Principals.runAs(token, () -> {
                    authorizer.checkList("task", "p1");
                    return null;
                }))
                .isInstanceOf(ForbiddenException.class);
    }

    @Test
    void planScopedTokenStaysInItsPlan() {
        Principal token = resolve(issue(ADMIN, null, "{\"constraints\":{\"plan\":\"p1\"}}"));

        assertThat(authorizer.allows(token, "plan", Verb.CREATE)).isFalse();
        Principals.runAs(token, () -> {
            authorizer.checkResource("task", Verb.GET, "p1", "t1", JSON.createObjectNode(), true);
            authorizer.checkList("task", "p1");
            return null;
        });
        assertThatThrownBy(() -> Principals.runAs(token, () -> {
                    authorizer.checkResource("task", Verb.GET, "p2", "t1", JSON.createObjectNode(), true);
                    return null;
                }))
                .isInstanceOf(ForbiddenException.class);
        assertThatThrownBy(() -> Principals.runAs(token, () -> {
                    authorizer.checkList("task", "p2");
                    return null;
                }))
                .isInstanceOf(ForbiddenException.class);
    }

    @Test
    void constrainedTokenCannotIssueATokenForAnotherTask() {
        Principal token = resolve(issue(ADMIN, null, "{\"constraints\":{\"task\":\"t1\"}}"));

        assertThatThrownBy(
                        () -> tokens.issue(
                                token,
                                null,
                                parse(
                                        "{\"rules\":[{\"types\":[\"task\"],\"verbs\":[\"get\"]}],\"constraints\":{\"task\":\"t2\"}}")))
                .isInstanceOf(ForbiddenException.class);
    }

    @Test
    void unknownConstraintIsRefused() {
        assertThatThrownBy(() -> parse("{\"constraints\":{\"owner\":\"x\"}}")).isInstanceOf(InvalidException.class);
    }

    @Test
    void tokensStayValidAfterKeyRotationAndTheKeysArePublicOnly() throws IOException {
        String token = issue(AGENT, null, "{}");

        signer.rotate();

        assertThat(tokens.resolve(token)).isPresent();
        assertThat(tokens.publicJwks()).doesNotContain("\"d\":");
    }
}
