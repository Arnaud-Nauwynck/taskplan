package org.taskplan.server.api;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.net.http.HttpResponse;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;

/** The server root plan as the implicit ancestor of every plan (PRD.md, Server root plan). */
@SpringBootTest(webEnvironment = WebEnvironment.RANDOM_PORT)
class RootPlanVisibilityTest extends HttpApiTest {

    @BeforeEach
    void seed() throws IOException, InterruptedException {
        // its own type: an object in root shows in every list of its type, those of other test classes included
        ensureType("{\"id\":\"rootnote\",\"idStrategy\":\"name\",\"scope\":\"plan\"}");
        ensurePlan("rv");
        ensurePlan("rv.b");
        ensurePlan("rv2");
        HttpResponse<String> created =
                send("POST", "/api/v1/plans/root/rootnote", JSON_TYPE, null, "{\"id\":\"n-server\"}");
        assertThat(created.statusCode()).isIn(201, 409);
    }

    @Test
    void anObjectOfTheRootPlanIsReadAndListedFromEveryPlan() throws IOException, InterruptedException {
        for (String plan : new String[] {"rv", "rv.b", "rv2"}) {
            HttpResponse<String> got = send("GET", "/api/v1/plans/" + plan + "/rootnote/n-server", null, null, null);
            assertThat(got.statusCode()).isEqualTo(200);
            assertThat(JSON.readTree(got.body()).get("plan").stringValue()).isEqualTo("root");

            HttpResponse<String> listed = send("GET", "/api/v1/plans/" + plan + "/rootnote", null, null, null);
            assertThat(listed.body()).contains("n-server");
            HttpResponse<String> own =
                    send("GET", "/api/v1/plans/" + plan + "/rootnote?inherit=false", null, null, null);
            assertThat(own.body()).doesNotContain("n-server");
        }
    }

    @Test
    void theRootObjectIsReadOnlyThroughAPlanAndItsIdIsTaken() throws IOException, InterruptedException {
        HttpResponse<String> delete = send("DELETE", "/api/v1/plans/rv/rootnote/n-server", null, null, null);
        assertThat(delete.statusCode()).isEqualTo(409);
        assertThat(problemCode(delete)).isEqualTo("inherited_object");

        HttpResponse<String> shadow =
                send("POST", "/api/v1/plans/rv/rootnote", JSON_TYPE, null, "{\"id\":\"n-server\"}");
        assertThat(shadow.statusCode()).isEqualTo(409);
        assertThat(problemCode(shadow)).isEqualTo("already_exists");

        send("POST", "/api/v1/plans/rv/rootnote", JSON_TYPE, null, "{\"id\":\"n-rv\"}");
        HttpResponse<String> above = send("POST", "/api/v1/plans/root/rootnote", JSON_TYPE, null, "{\"id\":\"n-rv\"}");
        assertThat(above.statusCode()).isEqualTo(409);
        assertThat(problemCode(above)).isEqualTo("already_exists");
    }

    @Test
    void aTaskMayBeBlockedByATaskOfTheRootPlan() throws IOException, InterruptedException {
        // never ready: a ready task in root would be in the ready list of every plan, those of other test classes too
        HttpResponse<String> blocker = send(
                "POST",
                "/api/v1/plans/root/task",
                JSON_TYPE,
                null,
                "{\"title\":\"server-wide\",\"spec\":\"s\",\"notBefore\":\"2999-01-01T00:00:00Z\"}");
        assertThat(blocker.statusCode()).as(blocker.body()).isEqualTo(201);
        String id = JSON.readTree(blocker.body()).get("id").stringValue();

        assertThat(send("GET", "/api/v1/plans/rv/task/" + id, null, null, null).statusCode())
                .isEqualTo(200);
        HttpResponse<String> blocked = send(
                "POST",
                "/api/v1/plans/rv/task",
                JSON_TYPE,
                null,
                "{\"title\":\"waits\",\"spec\":\"s\",\"blockedBy\":[\"" + id + "\"]}");
        assertThat(blocked.statusCode()).as(blocked.body()).isEqualTo(201);
    }

    @Test
    void theRootPlanCannotBeDeleted() throws IOException, InterruptedException {
        HttpResponse<String> refused = send("DELETE", "/api/v1/plans/root?cascade=true", null, null, null);
        assertThat(refused.statusCode()).isEqualTo(400);
        assertThat(problemCode(refused)).isEqualTo("invalid");
    }
}
