package org.taskplan.server.api;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.net.http.HttpResponse;
import java.util.function.Function;
import org.junit.jupiter.api.BeforeEach;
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

/**
 * The admission chain on the HTTP write path, with fake hooks registered as beans. The hooks only act on plan {@value
 * #PLAN} so the other API tests sharing no context with this one are unaffected either way.
 */
@SpringBootTest(webEnvironment = WebEnvironment.RANDOM_PORT)
@Import(AdmissionEndpointTest.FakeHooks.class)
class AdmissionEndpointTest extends HttpApiTest {

    static final String PLAN = "adm";
    static final String TASKS = "/api/v1/plans/" + PLAN + "/task";

    /** Fake hooks: a mutating stamp, a mutating tamper, and two validating rejections. */
    @TestConfiguration(proxyBeanMethods = false)
    static class FakeHooks {

        @Bean
        AdmissionHook stampHook() {
            return new FakeHook(
                    "stamp",
                    AdmissionHook.Phase.MUTATING,
                    0,
                    r -> AdmissionResponse.allow(patch("[{\"op\":\"add\",\"path\":\"/stamped\",\"value\":true}]")));
        }

        /** Tries to change a server-set field, which the chain must refuse. */
        @Bean
        AdmissionHook tamperHook() {
            return new FakeHook(
                    "tamper",
                    AdmissionHook.Phase.MUTATING,
                    5,
                    r -> "tamper".equals(titleOf(r))
                            ? AdmissionResponse.allow(
                                    patch("[{\"op\":\"replace\",\"path\":\"/plan\",\"value\":\"other\"}]"))
                            : AdmissionResponse.allow());
        }

        @Bean
        AdmissionHook noForbiddenHook() {
            return new FakeHook(
                    "no-forbidden",
                    AdmissionHook.Phase.VALIDATING,
                    0,
                    r -> "forbidden".equals(titleOf(r))
                            ? AdmissionResponse.deny("this title is forbidden")
                            : AdmissionResponse.allow());
        }

        @Bean
        AdmissionHook titleLengthHook() {
            return new FakeHook(
                    "title-length",
                    AdmissionHook.Phase.VALIDATING,
                    0,
                    r -> "too-long".equals(titleOf(r))
                            ? AdmissionResponse.deny(422, "title too long")
                            : AdmissionResponse.allow());
        }

        private static String titleOf(AdmissionRequest request) {
            JsonNode title = request.object() == null ? null : request.object().get("title");
            return title == null || !title.isString() ? null : title.stringValue();
        }
    }

    /** A hook that acts only on this test's plan. */
    static final class FakeHook implements AdmissionHook {
        private final String name;
        private final Phase phase;
        private final int order;
        private final Function<AdmissionRequest, AdmissionResponse> behaviour;

        FakeHook(String name, Phase phase, int order, Function<AdmissionRequest, AdmissionResponse> behaviour) {
            this.name = name;
            this.phase = phase;
            this.order = order;
            this.behaviour = behaviour;
        }

        @Override
        public String name() {
            return name;
        }

        @Override
        public Phase phase() {
            return phase;
        }

        @Override
        public int order() {
            return order;
        }

        @Override
        public AdmissionResponse review(AdmissionRequest request) {
            if (!PLAN.equals(request.plan())) {
                return AdmissionResponse.allow();
            }
            return behaviour.apply(request);
        }
    }

    static tools.jackson.databind.node.ArrayNode patch(String json) {
        return (tools.jackson.databind.node.ArrayNode) JSON.readTree(json);
    }

    @BeforeEach
    void plan() throws IOException, InterruptedException {
        ensurePlan(PLAN);
        registerBuiltin("stamp", "mutating", 0);
        registerBuiltin("tamper", "mutating", 5);
        registerBuiltin("no-forbidden", "validating", 0);
        registerBuiltin("title-length", "validating", 0);
    }

    /** Registers the admission-hook resource that runs the built-in {@code name} on tasks in this test's plan. */
    private void registerBuiltin(String name, String mode, int order) throws IOException, InterruptedException {
        String body = "{\"id\":\"" + name + "\",\"mode\":\"" + mode + "\",\"order\":" + order
                + ",\"match\":{\"types\":[\"task\"]},\"builtin\":\"" + name + "\",\"failurePolicy\":\"fail\"}";
        HttpResponse<String> response =
                send("POST", "/api/v1/plans/" + PLAN + "/admission-hook", JSON_TYPE, null, body);
        assertThat(response.statusCode()).isIn(201, 409);
    }

    @Test
    void mutatingHookPatchesTheStoredObject() throws IOException, InterruptedException {
        HttpResponse<String> created = send("POST", TASKS, JSON_TYPE, null, "{\"title\":\"ok\",\"spec\":\"s\"}");

        assertThat(created.statusCode()).isEqualTo(201);
        String id = JSON.readTree(created.body()).get("id").stringValue();
        HttpResponse<String> fetched = send("GET", TASKS + "/" + id, null, null, null);
        assertThat(JSON.readTree(fetched.body()).get("stamped").asBoolean()).isTrue();
    }

    @Test
    void validatingRejectionFailsTheWriteAndNamesTheHook() throws IOException, InterruptedException {
        int before = listedCount();

        HttpResponse<String> response =
                send("POST", TASKS, JSON_TYPE, null, "{\"title\":\"forbidden\",\"spec\":\"s\"}");

        assertThat(response.statusCode()).isEqualTo(403);
        assertThat(problemCode(response)).isEqualTo("admission_denied");
        JsonNode problem = JSON.readTree(response.body());
        assertThat(problem.get("hook").stringValue()).isEqualTo(PLAN + "/no-forbidden");
        assertThat(problem.get("detail").stringValue()).isEqualTo("this title is forbidden");
        assertThat(listedCount()).isEqualTo(before);
    }

    @Test
    void hookCanChooseTheRejectionStatus() throws IOException, InterruptedException {
        HttpResponse<String> response = send("POST", TASKS, JSON_TYPE, null, "{\"title\":\"too-long\",\"spec\":\"s\"}");

        assertThat(response.statusCode()).isEqualTo(422);
        assertThat(JSON.readTree(response.body()).get("hook").stringValue()).isEqualTo(PLAN + "/title-length");
    }

    @Test
    void hookCannotChangeServerSetFields() throws IOException, InterruptedException {
        HttpResponse<String> response = send("POST", TASKS, JSON_TYPE, null, "{\"title\":\"tamper\",\"spec\":\"s\"}");

        assertThat(response.statusCode()).isEqualTo(400);
        assertThat(problemCode(response)).isEqualTo("invalid");
    }

    @Test
    void rejectedReplaceAndPatchLeaveTheResourceAsItWas() throws IOException, InterruptedException {
        String id = createTask("keep");
        String path = TASKS + "/" + id;
        HttpResponse<String> current = send("GET", path, null, null, null);
        String etag = current.headers().firstValue("ETag").orElseThrow();

        HttpResponse<String> replaced = send("PUT", path, JSON_TYPE, etag, "{\"title\":\"forbidden\",\"spec\":\"s\"}");
        HttpResponse<String> patched =
                send("PATCH", path, PATCH_TYPE, null, "{\"title\":\"forbidden\",\"spec\":\"s\"}");

        assertThat(replaced.statusCode()).isEqualTo(403);
        assertThat(patched.statusCode()).isEqualTo(403);
        assertThat(JSON.readTree(send("GET", path, null, null, null).body())
                        .get("title")
                        .stringValue())
                .isEqualTo("keep");
    }

    @Test
    void dryRunCreateReturnsTheAdmittedObjectAndPersistsNothing() throws IOException, InterruptedException {
        int before = listedCount();

        HttpResponse<String> response =
                send("POST", TASKS + "?dryRun=true", JSON_TYPE, null, "{\"title\":\"would-be\",\"spec\":\"s\"}");

        assertThat(response.statusCode()).isEqualTo(201);
        JsonNode admitted = JSON.readTree(response.body());
        assertThat(admitted.get("stamped").asBoolean()).isTrue();
        assertThat(admitted.get("title").stringValue()).isEqualTo("would-be");
        assertThat(send("GET", TASKS + "/" + admitted.get("id").stringValue(), null, null, null)
                        .statusCode())
                .isEqualTo(404);
        assertThat(listedCount()).isEqualTo(before);
    }

    @Test
    void dryRunStillRunsTheRejections() throws IOException, InterruptedException {
        int before = listedCount();

        HttpResponse<String> response =
                send("POST", TASKS + "?dryRun=true", JSON_TYPE, null, "{\"title\":\"forbidden\",\"spec\":\"s\"}");

        assertThat(response.statusCode()).isEqualTo(403);
        assertThat(JSON.readTree(response.body()).get("hook").stringValue()).isEqualTo(PLAN + "/no-forbidden");
        assertThat(listedCount()).isEqualTo(before);
    }

    @Test
    void dryRunPatchReplaceAndDeletePersistNothing() throws IOException, InterruptedException {
        String id = createTask("original");
        String path = TASKS + "/" + id;
        String etag =
                send("GET", path, null, null, null).headers().firstValue("ETag").orElseThrow();

        HttpResponse<String> patched =
                send("PATCH", path + "?dryRun=true", PATCH_TYPE, null, "{\"title\":\"patched\"}");
        HttpResponse<String> replaced =
                send("PUT", path + "?dryRun=true", JSON_TYPE, etag, "{\"title\":\"replaced\",\"spec\":\"s\"}");
        HttpResponse<String> deleted = send("DELETE", path + "?dryRun=true", null, etag, null);

        assertThat(patched.statusCode()).isEqualTo(200);
        assertThat(JSON.readTree(patched.body()).get("title").stringValue()).isEqualTo("patched");
        assertThat(replaced.statusCode()).isEqualTo(200);
        assertThat(JSON.readTree(replaced.body()).get("title").stringValue()).isEqualTo("replaced");
        assertThat(deleted.statusCode()).isEqualTo(200);
        HttpResponse<String> stored = send("GET", path, null, null, null);
        assertThat(stored.statusCode()).isEqualTo(200);
        assertThat(JSON.readTree(stored.body()).get("title").stringValue()).isEqualTo("original");
        assertThat(stored.headers().firstValue("ETag")).hasValue(etag);
    }

    @Test
    void dryRunWithAStaleVersionIsAConflict() throws IOException, InterruptedException {
        String id = createTask("v1");
        String path = TASKS + "/" + id;
        String etag =
                send("GET", path, null, null, null).headers().firstValue("ETag").orElseThrow();
        assertThat(send("PATCH", path, PATCH_TYPE, null, "{\"title\":\"v2\"}").statusCode())
                .isEqualTo(200);

        HttpResponse<String> response =
                send("PUT", path + "?dryRun=true", JSON_TYPE, etag, "{\"title\":\"stale\",\"spec\":\"s\"}");

        assertThat(response.statusCode()).isEqualTo(409);
        assertThat(problemCode(response)).isEqualTo("version_conflict");
    }

    private String createTask(String title) throws IOException, InterruptedException {
        return createDay(PLAN, "task", "{\"title\":\"" + title + "\",\"spec\":\"s\"}");
    }

    private int listedCount() throws IOException, InterruptedException {
        HttpResponse<String> listed = send("GET", TASKS + "?limit=500", null, null, null);
        return JSON.readTree(listed.body()).get("items").size();
    }
}
