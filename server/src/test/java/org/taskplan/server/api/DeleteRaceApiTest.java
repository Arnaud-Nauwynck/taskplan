package org.taskplan.server.api;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.net.http.HttpResponse;
import java.util.concurrent.atomic.AtomicReference;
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
 * A write that lands between the read and the commit of a delete (or of a create a delete could orphan). The interleaving
 * is made deterministic by an admission hook, which runs exactly there.
 */
@SpringBootTest(webEnvironment = WebEnvironment.RANDOM_PORT)
@Import(DeleteRaceApiTest.Hooks.class)
class DeleteRaceApiTest extends HttpApiTest {

    private static final String ITEMS = "/api/v1/plans/race/race-item";

    /** The write to make during the next review of {@code verb} on {@code id}. */
    private record Interleaved(AdmissionRequest.Verb verb, String id, Write write) {}

    private interface Write {
        HttpResponse<String> run() throws IOException, InterruptedException;
    }

    private static final AtomicReference<Interleaved> NEXT = new AtomicReference<>();
    private static final AtomicReference<HttpResponse<String>> DONE = new AtomicReference<>();

    @TestConfiguration(proxyBeanMethods = false)
    static class Hooks {

        @Bean
        AdmissionHook interleave() {
            return new AdmissionHook() {
                @Override
                public String name() {
                    return "interleave";
                }

                @Override
                public Phase phase() {
                    return Phase.VALIDATING;
                }

                @Override
                public AdmissionResponse review(AdmissionRequest request) {
                    Interleaved next = NEXT.get();
                    if (next != null
                            && next.verb() == request.verb()
                            && next.id().equals(request.id())
                            && NEXT.compareAndSet(next, null)) {
                        try {
                            DONE.set(next.write().run());
                        } catch (IOException | InterruptedException e) {
                            throw new IllegalStateException(e);
                        }
                    }
                    return AdmissionResponse.allow();
                }
            };
        }
    }

    @BeforeEach
    void setUp() throws IOException, InterruptedException {
        NEXT.set(null);
        DONE.set(null);
        ensurePlan("race");
        ensureType("{\"id\":\"race-item\",\"idStrategy\":\"name\",\"scope\":\"plan\"}");
        HttpResponse<String> hook = send(
                "POST",
                "/api/v1/plans/root/admission-hook",
                JSON_TYPE,
                null,
                "{\"id\":\"interleave\",\"mode\":\"validating\",\"builtin\":\"interleave\","
                        + "\"match\":{\"types\":[\"race-item\",\"race-temp\",\"type\"]},\"failurePolicy\":\"fail\"}");
        assertThat(hook.statusCode()).as(hook.body()).isIn(201, 409);
    }

    @Test
    void aFinalizerAddedDuringADeleteKeepsTheObject() throws Exception {
        String etag = createItem("finalized", "{\"id\":\"finalized\"}");
        during(
                AdmissionRequest.Verb.DELETE,
                "finalized",
                () -> send("PATCH", ITEMS + "/finalized", PATCH_TYPE, etag, "{\"finalizers\":[\"test/hold\"]}"));

        HttpResponse<String> delete = send("DELETE", ITEMS + "/finalized", null, null, null);

        assertThat(DONE.get().statusCode()).isEqualTo(200);
        assertThat(delete.statusCode()).as(delete.body()).isEqualTo(202);
        assertThat(send("GET", ITEMS + "/finalized", null, null, null).statusCode())
                .isEqualTo(200);
    }

    @Test
    void anUpdateDuringADeleteWithFinalizersIsKept() throws Exception {
        createItem("updated", "{\"id\":\"updated\",\"note\":\"old\",\"finalizers\":[\"test/hold\"]}");
        during(
                AdmissionRequest.Verb.DELETE,
                "updated",
                () -> send("PATCH", ITEMS + "/updated", PATCH_TYPE, null, "{\"note\":\"new\"}"));

        HttpResponse<String> delete = send("DELETE", ITEMS + "/updated", null, null, null);

        assertThat(delete.statusCode()).as(delete.body()).isEqualTo(202);
        JsonNode stored = JSON.readTree(delete.body());
        assertThat(stored.get("note").stringValue()).isEqualTo("new");
        assertThat(stored.get("deletionTime")).isNotNull();
    }

    @Test
    void anUpdateDuringAConditionalDeleteIsAConflict() throws Exception {
        String etag = createItem("conditional", "{\"id\":\"conditional\",\"finalizers\":[\"test/hold\"]}");
        during(
                AdmissionRequest.Verb.DELETE,
                "conditional",
                () -> send("PATCH", ITEMS + "/conditional", PATCH_TYPE, null, "{\"note\":\"new\"}"));

        HttpResponse<String> delete = send("DELETE", ITEMS + "/conditional", null, etag, null);

        assertThat(delete.statusCode()).as(delete.body()).isEqualTo(409);
        assertThat(problemCode(delete)).isEqualTo("version_conflict");
    }

    @Test
    void aPlanDeletedDuringACreateGetsNoResource() throws Exception {
        ensurePlan("race.gone");
        during(
                AdmissionRequest.Verb.CREATE,
                "orphan",
                () -> send("DELETE", "/api/v1/plans/race.gone", null, null, null));

        HttpResponse<String> create =
                send("POST", "/api/v1/plans/race.gone/race-item", JSON_TYPE, null, "{\"id\":\"orphan\"}");

        assertThat(DONE.get().statusCode()).isEqualTo(200);
        assertThat(create.statusCode()).as(create.body()).isEqualTo(404);
    }

    @Test
    void aTypeDeletedDuringACreateGetsNoResource() throws Exception {
        ensureType("{\"id\":\"race-temp\",\"idStrategy\":\"name\",\"scope\":\"plan\"}");
        during(
                AdmissionRequest.Verb.CREATE,
                "orphan",
                () -> send("DELETE", "/api/v1/plans/root/type/race-temp", null, null, null));

        HttpResponse<String> create =
                send("POST", "/api/v1/plans/race/race-temp", JSON_TYPE, null, "{\"id\":\"orphan\"}");

        assertThat(DONE.get().statusCode()).isEqualTo(200);
        assertThat(create.statusCode()).as(create.body()).isEqualTo(404);
    }

    @Test
    void aResourceCreatedDuringATypeDeleteKeepsTheType() throws Exception {
        ensureType("{\"id\":\"race-late\",\"idStrategy\":\"name\",\"scope\":\"plan\"}");
        during(
                AdmissionRequest.Verb.DELETE,
                "race-late",
                () -> send("POST", "/api/v1/plans/race/race-late", JSON_TYPE, null, "{\"id\":\"late\"}"));

        HttpResponse<String> delete = send("DELETE", "/api/v1/plans/root/type/race-late", null, null, null);

        assertThat(DONE.get().statusCode()).isEqualTo(201);
        assertThat(delete.statusCode()).as(delete.body()).isEqualTo(409);
        assertThat(problemCode(delete)).isEqualTo("type_in_use");
    }

    private static void during(AdmissionRequest.Verb verb, String id, Write write) {
        NEXT.set(new Interleaved(verb, id, write));
    }

    /** Creates a race-item and returns its ETag. */
    private String createItem(String id, String body) throws IOException, InterruptedException {
        HttpResponse<String> created = send("POST", ITEMS, JSON_TYPE, null, body);
        assertThat(created.statusCode()).as("%s: %s", id, created.body()).isEqualTo(201);
        return created.headers().firstValue("ETag").orElseThrow();
    }
}
