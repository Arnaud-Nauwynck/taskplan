package org.taskplan.server.admission.builtin;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
import java.time.Instant;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.taskplan.server.admission.AdmissionHook;
import org.taskplan.server.admission.AdmissionRequest;
import org.taskplan.server.admission.AdmissionResponse;
import org.taskplan.server.core.Resource;
import org.taskplan.server.core.ResourceStore;
import org.taskplan.server.core.TypeCatalog;
import org.taskplan.server.security.Authorizer;
import org.taskplan.server.security.BuiltinRoles;
import org.taskplan.server.security.Principal;
import org.taskplan.server.security.Principal.PrincipalKind;
import org.taskplan.server.security.Principals;
import org.taskplan.server.store.memory.InMemoryResourceStore;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/** The {@code review-approval-check} built-in hook (PRD.md, D8 Human-in-the-loop review). */
class ReviewApprovalCheckHookTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final Instant NOW = Instant.parse("2026-12-22T10:00:00Z");
    private static final Principal AGENT = new Principal(PrincipalKind.SERVICE_ACCOUNT, "agent", Set.of());
    private static final Principal PLANNER = new Principal(PrincipalKind.USER, "planner", Set.of());
    private static final Principal ADMIN = Principal.user(Authorizer.BREAK_GLASS_ADMIN);

    private final ResourceStore store = new InMemoryResourceStore(Clock.systemUTC());
    private final Authorizer authorizer = seededAuthorizer();
    private final AdmissionHook hook = new ReviewApprovalCheckHook(authorizer);

    private Authorizer seededAuthorizer() {
        BuiltinRoles.seed(store, Clock.systemUTC());
        binding("bind-agent", PrincipalKind.SERVICE_ACCOUNT, "agent", BuiltinRoles.AGENT);
        binding("bind-planner", PrincipalKind.USER, "planner", BuiltinRoles.PLANNER);
        return new Authorizer(store, Set.of(ADMIN));
    }

    private void binding(String id, PrincipalKind kind, String subject, String role) {
        ObjectNode body = JSON.createObjectNode();
        body.putArray("subjects").addObject().put("kind", kind.prefix()).put("name", subject);
        body.put("roleRef", role);
        store.create(new Resource(
                "role-binding", TypeCatalog.ROOT_PLAN, id, 0, NOW, NOW, "test", "test", Map.of(), null, body));
    }

    private static ObjectNode task(String json) {
        try {
            return (ObjectNode) JSON.readTree(json);
        } catch (Exception e) {
            throw new IllegalArgumentException(e);
        }
    }

    private static AdmissionRequest request(AdmissionRequest.Verb verb, ObjectNode object, ObjectNode old) {
        return new AdmissionRequest("uid", verb, "task", "root", "t1", "test", object, old, false);
    }

    private AdmissionResponse reviewAs(Principal principal, AdmissionRequest request) {
        return Principals.runAs(principal, () -> hook.review(request));
    }

    @Test
    void isAValidatingHookNamedReviewApprovalCheck() {
        assertThat(hook.name()).isEqualTo("review-approval-check");
        assertThat(hook.phase()).isEqualTo(AdmissionHook.Phase.VALIDATING);
    }

    @Test
    void completingATaskThatStillNeedsReviewIsRejected() {
        ObjectNode old = task("{\"status\":\"started\",\"labels\":{\"review\":\"required\"}}");
        ObjectNode done = task("{\"status\":\"completed\",\"labels\":{\"review\":\"required\"}}");
        for (Principal principal : new Principal[] {AGENT, PLANNER, ADMIN}) {
            AdmissionResponse response = reviewAs(principal, request(AdmissionRequest.Verb.PATCH, done, old));
            assertThat(response.allowed()).isFalse();
            assertThat(response.code()).isEqualTo(422);
            assertThat(response.message()).startsWith("review-pending");
        }
        assertThat(reviewAs(AGENT, request(AdmissionRequest.Verb.CREATE, done, null))
                        .allowed())
                .isFalse();
    }

    @Test
    void anApprovedTaskMayBeCompletedByAnAgent() {
        ObjectNode old = task("{\"status\":\"started\",\"labels\":{\"review\":\"approved\"}}");
        ObjectNode done = task("{\"status\":\"completed\",\"labels\":{\"review\":\"approved\"}}");
        assertThat(reviewAs(AGENT, request(AdmissionRequest.Verb.PATCH, done, old))
                        .allowed())
                .isTrue();
    }

    @Test
    void onlyAPlannerOrAdminMayApprove() {
        ObjectNode old = task("{\"status\":\"started\",\"labels\":{\"review\":\"required\"}}");
        ObjectNode approved = task("{\"status\":\"started\",\"labels\":{\"review\":\"approved\"}}");
        AdmissionResponse response = reviewAs(AGENT, request(AdmissionRequest.Verb.PATCH, approved, old));
        assertThat(response.allowed()).isFalse();
        assertThat(response.code()).isEqualTo(422);
        assertThat(reviewAs(AGENT, request(AdmissionRequest.Verb.CREATE, approved, null))
                        .allowed())
                .isFalse();
        assertThat(reviewAs(PLANNER, request(AdmissionRequest.Verb.PATCH, approved, old))
                        .allowed())
                .isTrue();
        assertThat(reviewAs(ADMIN, request(AdmissionRequest.Verb.PATCH, approved, old))
                        .allowed())
                .isTrue();
    }

    @Test
    void onlyAPlannerOrAdminMayChangeOrRemoveTheLabelOnceSet() {
        for (String review : new String[] {"required", "approved", "other"}) {
            ObjectNode old = task("{\"status\":\"started\",\"labels\":{\"review\":\"" + review + "\"}}");
            for (String json : new String[] {
                "{\"status\":\"started\",\"labels\":{\"area\":\"x\"}}",
                "{\"status\":\"started\",\"labels\":{\"review\":\"no\"}}",
                "{\"status\":\"started\"}",
                "{\"status\":\"completed\"}"
            }) {
                for (AdmissionRequest.Verb verb :
                        new AdmissionRequest.Verb[] {AdmissionRequest.Verb.PATCH, AdmissionRequest.Verb.REPLACE}) {
                    AdmissionResponse response = reviewAs(AGENT, request(verb, task(json), old));
                    assertThat(response.allowed())
                            .as("%s %s %s", review, verb, json)
                            .isFalse();
                    assertThat(response.code()).isEqualTo(422);
                    assertThat(reviewAs(PLANNER, request(verb, task(json), old))
                                    .allowed())
                            .isTrue();
                    assertThat(reviewAs(ADMIN, request(verb, task(json), old)).allowed())
                            .isTrue();
                }
            }
        }
    }

    @Test
    void anyoneMayAskForAReviewOfATaskWithoutTheLabel() {
        ObjectNode old = task("{\"status\":\"started\"}");
        ObjectNode asked = task("{\"status\":\"started\",\"labels\":{\"review\":\"required\"}}");
        assertThat(reviewAs(AGENT, request(AdmissionRequest.Verb.PATCH, asked, old))
                        .allowed())
                .isTrue();
    }

    @Test
    void aTaskWithoutTheLabelIsNotGated() {
        ObjectNode old = task("{\"status\":\"started\"}");
        ObjectNode done = task("{\"status\":\"completed\",\"labels\":{\"area\":\"x\"}}");
        assertThat(reviewAs(AGENT, request(AdmissionRequest.Verb.PATCH, done, old))
                        .allowed())
                .isTrue();
    }

    @Test
    void unrelatedEditsOfACompletedOrApprovedTaskPass() {
        ObjectNode completed = task("{\"status\":\"completed\",\"title\":\"a\",\"labels\":{\"review\":\"required\"}}");
        ObjectNode retitled = task("{\"status\":\"completed\",\"title\":\"b\",\"labels\":{\"review\":\"required\"}}");
        assertThat(reviewAs(AGENT, request(AdmissionRequest.Verb.PATCH, retitled, completed))
                        .allowed())
                .isTrue();
        ObjectNode approved = task("{\"title\":\"a\",\"labels\":{\"review\":\"approved\"}}");
        ObjectNode edited = task("{\"title\":\"b\",\"labels\":{\"review\":\"approved\"}}");
        assertThat(reviewAs(AGENT, request(AdmissionRequest.Verb.PATCH, edited, approved))
                        .allowed())
                .isTrue();
    }
}
