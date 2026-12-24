package org.taskplan.server.api;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.net.http.HttpResponse;
import java.util.function.Function;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.taskplan.server.admission.AdmissionHook;
import org.taskplan.server.admission.AdmissionRequest;
import org.taskplan.server.admission.AdmissionResponse;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;

/**
 * {@code admission-hook} resources on the HTTP write path: plan scope, matching, failure policy, the bypass for hook
 * writes and the checks made when a hook is written. Each test uses its own plans; the hooks named in the request bodies
 * are the built-ins below.
 */
@SpringBootTest(webEnvironment = WebEnvironment.RANDOM_PORT)
@Import(AdmissionHookEndpointTest.Builtins.class)
class AdmissionHookEndpointTest extends HttpApiTest {

    /** In-process hooks the tests refer to by name. Each refuses or fails on one title only. */
    @TestConfiguration(proxyBeanMethods = false)
    static class Builtins {

        @Bean
        AdmissionHook denyProbe() {
            return new Builtin(
                    "deny-probe",
                    r -> "probe".equals(titleOf(r))
                            ? AdmissionResponse.deny("probe refused")
                            : AdmissionResponse.allow());
        }

        /** Refuses the title {@code root-probe}; registered in the root plan in the tests, so it is server-wide. */
        @Bean
        AdmissionHook denyRootProbe() {
            return new Builtin(
                    "deny-root-probe",
                    r -> "root-probe".equals(titleOf(r))
                            ? AdmissionResponse.deny("root probe refused")
                            : AdmissionResponse.allow());
        }

        @Bean
        AdmissionHook explode() {
            return new Builtin("explode", r -> {
                if ("boom".equals(titleOf(r))) {
                    throw new IllegalStateException("kaboom");
                }
                return AdmissionResponse.allow();
            });
        }

        /** For a mutating hook: returns a patch that cannot apply to a task titled {@code bad-patch}. */
        @Bean
        AdmissionHook badPatch() {
            return new Builtin(
                    "bad-patch",
                    r -> "bad-patch".equals(titleOf(r))
                            ? AdmissionResponse.allow(
                                    (ArrayNode) JSON.readTree("[{\"op\":\"remove\",\"path\":\"/missing\"}]"))
                            : AdmissionResponse.allow());
        }

        @Bean
        AdmissionHook freeze() {
            return new Builtin("freeze", r -> AdmissionResponse.deny("frozen"));
        }
    }

    /** A built-in that acts through {@code behaviour}; its phase and order come from the resource that names it. */
    static final class Builtin implements AdmissionHook {
        private final String name;
        private final Function<AdmissionRequest, AdmissionResponse> behaviour;

        Builtin(String name, Function<AdmissionRequest, AdmissionResponse> behaviour) {
            this.name = name;
            this.behaviour = behaviour;
        }

        @Override
        public String name() {
            return name;
        }

        @Override
        public Phase phase() {
            return Phase.VALIDATING;
        }

        @Override
        public AdmissionResponse review(AdmissionRequest request) {
            return behaviour.apply(request);
        }
    }

    private static String titleOf(AdmissionRequest request) {
        JsonNode source = request.object() != null ? request.object() : request.oldObject();
        JsonNode title = source == null ? null : source.get("title");
        return title == null || !title.isString() ? null : title.stringValue();
    }

    /** A validating hook body running {@code builtin} on the given types, optionally narrowed by extra match members. */
    private static String hookBody(String builtin, String failurePolicy, String matchExtra) {
        return "{\"mode\":\"validating\",\"match\":{\"types\":[\"task\"]" + matchExtra + "},\"builtin\":\"" + builtin
                + "\",\"failurePolicy\":\"" + failurePolicy + "\"}";
    }

    private void hook(String plan, String name, String body) throws IOException, InterruptedException {
        if (!"root".equals(plan)) {
            ensurePlan(plan);
        }
        assertThat(createHook(plan, name, body).statusCode()).isIn(201, 409);
    }

    /** Posts an admission-hook named {@code name}; the id goes in the body, as for every name-strategy type. */
    private HttpResponse<String> createHook(String plan, String name, String body)
            throws IOException, InterruptedException {
        String withId = "{\"id\":\"" + name + "\"," + body.substring(1);
        return send("POST", "/api/v1/plans/" + plan + "/admission-hook", JSON_TYPE, null, withId);
    }

    /** Creates a task; the builtin task schema requires a spec, so one is added to every body. */
    private HttpResponse<String> createTask(String plan, String json) throws IOException, InterruptedException {
        String withSpec = json.replaceFirst("\\{", "{\"spec\":\"s\",");
        return send("POST", "/api/v1/plans/" + plan + "/task", JSON_TYPE, null, withSpec);
    }

    private static String hookNameOf(HttpResponse<String> response) {
        return JSON.readTree(response.body()).get("hook").stringValue();
    }

    @Test
    void hookGuardsItsPlanAndSubPlansOnly() throws IOException, InterruptedException {
        ensurePlan("scope");
        ensurePlan("scope.b");
        ensurePlan("scope.b.c");
        hook("scope.b", "probe-b", hookBody("deny-probe", "fail", ""));

        HttpResponse<String> above = createTask("scope", "{\"title\":\"probe\"}");
        HttpResponse<String> here = createTask("scope.b", "{\"title\":\"probe\"}");
        HttpResponse<String> below = createTask("scope.b.c", "{\"title\":\"probe\"}");
        HttpResponse<String> other = createTask("scope.b", "{\"title\":\"fine\"}");

        assertThat(above.statusCode()).isEqualTo(201);
        assertThat(here.statusCode()).isEqualTo(403);
        assertThat(hookNameOf(here)).isEqualTo("scope.b/probe-b");
        assertThat(below.statusCode()).isEqualTo(403);
        assertThat(hookNameOf(below)).isEqualTo("scope.b/probe-b");
        assertThat(other.statusCode()).isEqualTo(201);
    }

    @Test
    void rootPlanHookIsServerWide() throws IOException, InterruptedException {
        hook("root", "deny-root-probe", hookBody("deny-root-probe", "fail", ""));
        ensurePlan("scope");

        HttpResponse<String> response = createTask("scope", "{\"title\":\"root-probe\"}");

        assertThat(response.statusCode()).isEqualTo(403);
        assertThat(hookNameOf(response)).isEqualTo("root/deny-root-probe");
    }

    @Test
    void labelSelectorNarrowsTheHookToMatchingObjects() throws IOException, InterruptedException {
        hook("lbl", "gold-only", hookBody("deny-probe", "fail", ",\"labelSelector\":\"tier=gold\""));

        HttpResponse<String> gold = createTask("lbl", "{\"title\":\"probe\",\"labels\":{\"tier\":\"gold\"}}");
        HttpResponse<String> silver = createTask("lbl", "{\"title\":\"probe\",\"labels\":{\"tier\":\"silver\"}}");
        HttpResponse<String> unlabelled = createTask("lbl", "{\"title\":\"probe\"}");

        assertThat(gold.statusCode()).isEqualTo(403);
        assertThat(hookNameOf(gold)).isEqualTo("lbl/gold-only");
        assertThat(silver.statusCode()).isEqualTo(201);
        assertThat(unlabelled.statusCode()).isEqualTo(201);
    }

    @Test
    void verbsNarrowTheHookToTheWritesNamed() throws IOException, InterruptedException {
        hook("verbs", "no-delete-probe", hookBody("deny-probe", "fail", ",\"verbs\":[\"delete\"]"));

        HttpResponse<String> created = createTask("verbs", "{\"title\":\"probe\"}");
        assertThat(created.statusCode()).isEqualTo(201);
        String id = JSON.readTree(created.body()).get("id").stringValue();

        HttpResponse<String> deleted = send("DELETE", "/api/v1/plans/verbs/task/" + id, null, null, null);

        assertThat(deleted.statusCode()).isEqualTo(403);
        assertThat(hookNameOf(deleted)).isEqualTo("verbs/no-delete-probe");
    }

    @Test
    void failPolicyRejectsWhenTheHookErrors() throws IOException, InterruptedException {
        hook("fp", "explode-fail", hookBody("explode", "fail", ""));

        HttpResponse<String> response = createTask("fp", "{\"title\":\"boom\"}");

        assertThat(response.statusCode()).isEqualTo(500);
        assertThat(problemCode(response)).isEqualTo("admission_denied");
        assertThat(hookNameOf(response)).isEqualTo("fp/explode-fail");
        assertThat(JSON.readTree(response.body()).get("detail").stringValue()).contains("kaboom");
    }

    @Test
    void ignorePolicySkipsTheHookWhenItErrors() throws IOException, InterruptedException {
        hook("fi", "explode-ignore", hookBody("explode", "ignore", ""));

        HttpResponse<String> response = createTask("fi", "{\"title\":\"boom\"}");

        assertThat(response.statusCode()).isEqualTo(201);
    }

    @Test
    void failurePolicyCoversAPatchThatDoesNotApply() throws IOException, InterruptedException {
        hook("patch-i", "patch-ignore", hookBody("bad-patch", "ignore", "").replace("validating", "mutating"));
        hook("patch-f", "patch-fail", hookBody("bad-patch", "fail", "").replace("validating", "mutating"));

        HttpResponse<String> ignored = createTask("patch-i", "{\"title\":\"bad-patch\"}");
        HttpResponse<String> failed = createTask("patch-f", "{\"title\":\"bad-patch\"}");

        assertThat(ignored.statusCode()).isEqualTo(201);
        assertThat(failed.statusCode()).isEqualTo(500);
        assertThat(hookNameOf(failed)).isEqualTo("patch-f/patch-fail");
        assertThat(JSON.readTree(failed.body()).get("detail").stringValue()).contains("invalid patch");
    }

    @Test
    void removingTheSelectedLabelDoesNotAvoidTheHook() throws IOException, InterruptedException {
        hook("lblu", "gold-update", hookBody("deny-probe", "fail", ",\"labelSelector\":\"tier=gold\""));
        HttpResponse<String> created = createTask("lblu", "{\"title\":\"fine\",\"labels\":{\"tier\":\"gold\"}}");
        assertThat(created.statusCode()).isEqualTo(201);
        String id = JSON.readTree(created.body()).get("id").stringValue();

        HttpResponse<String> patched = send(
                "PATCH",
                "/api/v1/plans/lblu/task/" + id,
                "application/merge-patch+json",
                null,
                "{\"title\":\"probe\",\"labels\":{\"tier\":null}}");

        assertThat(patched.statusCode()).isEqualTo(403);
        assertThat(hookNameOf(patched)).isEqualTo("lblu/gold-update");
    }

    @Test
    void writesToAdmissionHooksBypassTheHooks() throws IOException, InterruptedException {
        // The freeze hook refuses every write to tasks and to hooks; hook writes must still go through.
        hook("bypass", "freeze", hookBody("freeze", "fail", "").replace("[\"task\"]", "[\"task\",\"admission-hook\"]"));
        assertThat(createTask("bypass", "{\"title\":\"x\"}").statusCode()).isEqualTo(403);

        HttpResponse<String> second = createHook("bypass", "second", hookBody("deny-probe", "fail", ""));
        HttpResponse<String> removed = send("DELETE", "/api/v1/plans/bypass/admission-hook/freeze", null, null, null);

        assertThat(second.statusCode()).isEqualTo(201);
        assertThat(removed.statusCode()).isEqualTo(200);
        assertThat(createTask("bypass", "{\"title\":\"x\"}").statusCode()).isEqualTo(201);
    }

    @Test
    void invalidHooksAreRefusedWhenWritten() throws IOException, InterruptedException {
        ensurePlan("validation");

        // Two forms at once: the schema's one-of.
        String twoForms = "{\"mode\":\"validating\",\"match\":{\"types\":[\"task\"]},\"builtin\":\"deny-probe\","
                + "\"expression\":\"true\",\"failurePolicy\":\"fail\"}";
        assertThat(createHook("validation", "two-forms", twoForms).statusCode()).isEqualTo(422);
        // No built-in of that name on this server.
        assertThat(createHook("validation", "unknown", hookBody("nope", "fail", ""))
                        .statusCode())
                .isEqualTo(400);
        // Order only means something to mutating hooks.
        String orderedValidating = "{\"mode\":\"validating\",\"order\":3,\"match\":{\"types\":[\"task\"]},"
                + "\"builtin\":\"deny-probe\",\"failurePolicy\":\"fail\"}";
        assertThat(createHook("validation", "ordered", orderedValidating).statusCode())
                .isEqualTo(400);
        // No failure policy.
        String noPolicy = "{\"mode\":\"validating\",\"match\":{\"types\":[\"task\"]},\"builtin\":\"deny-probe\"}";
        assertThat(createHook("validation", "no-policy", noPolicy).statusCode()).isEqualTo(422);
    }

    /** A validating CEL hook body on tasks; the expression must not contain double quotes. */
    private static String expressionBody(String expression, String failurePolicy) {
        return "{\"mode\":\"validating\",\"match\":{\"types\":[\"task\"]},\"expression\":\"" + expression
                + "\",\"failurePolicy\":\"" + failurePolicy + "\"}";
    }

    @Test
    void expressionHookEnforcesItsRule() throws IOException, InterruptedException {
        // The PRD example: a completed task must say why it closed.
        ensurePlan("cel");
        // not "close-reason": the built-in hook of that id is in the root plan, and ids are unique down the tree
        hook(
                "cel",
                "cel-close-reason",
                expressionBody("object.status != 'completed' || has(object.closeReason)", "fail"));

        HttpResponse<String> unexplained = createTask("cel", "{\"title\":\"a\",\"status\":\"completed\"}");
        HttpResponse<String> explained = createTask(
                "cel",
                "{\"title\":\"b\",\"status\":\"completed\",\"closeReason\":\"done\","
                        + "\"outputSummary\":\"did it\",\"outputFiles\":[]}");
        HttpResponse<String> open = createTask("cel", "{\"title\":\"c\",\"status\":\"unstarted\"}");

        assertThat(unexplained.statusCode()).isEqualTo(422);
        assertThat(hookNameOf(unexplained)).isEqualTo("cel/cel-close-reason");
        assertThat(explained.statusCode()).isEqualTo(201);
        assertThat(open.statusCode()).isEqualTo(201);
    }

    @Test
    void expressionHookCompileErrorsRefuseTheHookWhenWritten() throws IOException, InterruptedException {
        ensurePlan("celc");

        assertThat(createHook("celc", "syntax", expressionBody("object.status ==", "fail"))
                        .statusCode())
                .isEqualTo(422);
        assertThat(createHook("celc", "unknown-variable", expressionBody("nope == 1", "fail"))
                        .statusCode())
                .isEqualTo(422);
        // Must return a bool.
        assertThat(createHook("celc", "not-bool", expressionBody("1 + 2", "fail"))
                        .statusCode())
                .isEqualTo(422);
    }

    @Test
    void expressionHookOnlyValidates() throws IOException, InterruptedException {
        ensurePlan("celm");
        String mutating = "{\"mode\":\"mutating\",\"match\":{\"types\":[\"task\"]},\"expression\":\"true\","
                + "\"failurePolicy\":\"fail\"}";

        assertThat(createHook("celm", "mutate", mutating).statusCode()).isEqualTo(400);
    }

    @Test
    void expressionFalseRejectsWithTheHookMessage() throws IOException, InterruptedException {
        ensurePlan("celf");
        String body =
                "{\"mode\":\"validating\",\"match\":{\"types\":[\"task\"]},\"expression\":\"object.title != 'no'\","
                        + "\"message\":\"title may not be no\",\"failurePolicy\":\"fail\"}";
        assertThat(createHook("celf", "not-no", body).statusCode()).isEqualTo(201);

        HttpResponse<String> response = createTask("celf", "{\"title\":\"no\"}");

        assertThat(response.statusCode()).isEqualTo(422);
        assertThat(hookNameOf(response)).isEqualTo("celf/not-no");
        assertThat(JSON.readTree(response.body()).get("detail").stringValue()).contains("title may not be no");
    }

    @Test
    void runawayExpressionIsStoppedByTheCostLimit() throws IOException, InterruptedException {
        // 10^4 leaf evaluations, each a few nodes: well over the server's default cost limit of 10000 steps.
        String ten = "[1,2,3,4,5,6,7,8,9,10]";
        String runaway = ten + ".all(a, " + ten + ".all(b, " + ten + ".all(c, " + ten + ".all(d, a * b * c * d > 0))))";
        ensurePlan("celr");
        ensurePlan("celi");
        hook("celr", "runaway-fail", expressionBody(runaway, "fail"));
        hook("celi", "runaway-ignore", expressionBody(runaway, "ignore"));

        HttpResponse<String> failed = createTask("celr", "{\"title\":\"x\"}");
        HttpResponse<String> ignored = createTask("celi", "{\"title\":\"x\"}");

        assertThat(failed.statusCode()).isEqualTo(500);
        assertThat(hookNameOf(failed)).isEqualTo("celr/runaway-fail");
        assertThat(JSON.readTree(failed.body()).get("detail").stringValue()).contains("cost limit");
        assertThat(ignored.statusCode()).isEqualTo(201);
    }
}
