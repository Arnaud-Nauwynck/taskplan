package org.taskplan.server.api;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.net.http.HttpResponse;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.StreamSupport;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import tools.jackson.databind.JsonNode;

/**
 * The plan visibility table of PRD.md (Built-in type: plan), reproduced over the HTTP API. Plans: {@code vis}, {@code vis.b},
 * {@code vis.b.c} and the sibling {@code vis.d}. Each holds one name-id note.
 */
@SpringBootTest(webEnvironment = WebEnvironment.RANDOM_PORT)
class PlanVisibilityTest extends HttpApiTest {

    @BeforeEach
    void seed() throws IOException, InterruptedException {
        // Idempotent: the Spring context, and so the store, is shared with other test classes.
        ensureType("{\"id\":\"note\",\"idStrategy\":\"name\",\"scope\":\"plan\"}");
        ensurePlan("vis");
        ensurePlan("vis.b");
        ensurePlan("vis.b.c");
        ensurePlan("vis.d");
        ensureNote("vis", "n-root");
        ensureNote("vis.b", "n-b");
        ensureNote("vis.b.c", "n-bc");
        ensureNote("vis.d", "n-d");
    }

    @Test
    void readsSeeOwnAndAncestorObjectsOnly() throws IOException, InterruptedException {
        // From vis.b.c: itself, vis.b and vis are visible; the sibling vis.d is not.
        assertVisible("vis.b.c", "n-bc", "vis.b.c");
        assertVisible("vis.b.c", "n-b", "vis.b");
        assertVisible("vis.b.c", "n-root", "vis");
        assertHidden("vis.b.c", "n-d");

        // From vis.b: its child vis.b.c and the sibling vis.d are hidden.
        assertVisible("vis.b", "n-b", "vis.b");
        assertVisible("vis.b", "n-root", "vis");
        assertHidden("vis.b", "n-bc");
        assertHidden("vis.b", "n-d");

        // From vis: nothing below it is visible.
        assertVisible("vis", "n-root", "vis");
        assertHidden("vis", "n-b");
        assertHidden("vis", "n-bc");
        assertHidden("vis", "n-d");
    }

    @Test
    void listMergesOwnAndInheritedObjects() throws IOException, InterruptedException {
        assertThat(listedIds("vis.b.c", true)).containsExactlyInAnyOrder("n-bc", "n-b", "n-root");
        assertThat(listedIds("vis.b.c", false)).containsExactly("n-bc");
        assertThat(listedIds("vis.d", true)).containsExactlyInAnyOrder("n-d", "n-root");
        assertThat(listedIds("vis", true)).containsExactly("n-root");
    }

    @Test
    void subtreeListsOwnAndSubPlanObjectsAndIsExclusiveWithInherit() throws IOException, InterruptedException {
        // from vis: its own object and those of every sub-plan (vis.b, vis.b.c and vis.d)
        assertThat(listedSubtreeIds("vis")).containsExactlyInAnyOrder("n-root", "n-b", "n-bc", "n-d");
        // from vis.b: itself and vis.b.c, neither the ancestor nor the sibling
        assertThat(listedSubtreeIds("vis.b")).containsExactlyInAnyOrder("n-b", "n-bc");

        HttpResponse<String> both = send("GET", "/api/v1/plans/vis/note?subtree=true&inherit=true", null, null, null);
        assertThat(both.statusCode()).isEqualTo(400);
        assertThat(problemCode(both)).isEqualTo("invalid");
    }

    @Test
    void writesToMissingPlanAreNotFound() throws IOException, InterruptedException {
        HttpResponse<String> create = send("POST", "/api/v1/plans/vis.nope/note", JSON_TYPE, null, "{\"id\":\"n-x\"}");
        assertThat(create.statusCode()).isEqualTo(404);
        assertThat(problemCode(create)).isEqualTo("not_found");

        HttpResponse<String> list = send("GET", "/api/v1/plans/vis.nope/note", null, null, null);
        assertThat(list.statusCode()).isEqualTo(404);
    }

    @Test
    void writesThroughDescendantPathToInheritedObjectsAreRejected() throws IOException, InterruptedException {
        String path = "/api/v1/plans/vis.b.c/note/n-root";
        HttpResponse<String> put = send("PUT", path, JSON_TYPE, "\"1\"", "{\"text\":\"x\"}");
        assertInheritedConflict(put, "vis");
        assertInheritedConflict(send("PATCH", path, PATCH_TYPE, null, "{\"text\":\"x\"}"), "vis");
        assertInheritedConflict(send("DELETE", path, null, null, null), "vis");
    }

    @Test
    void idsAreUniqueAcrossTheWholePlanTree() throws IOException, InterruptedException {
        HttpResponse<String> ancestor =
                send("POST", "/api/v1/plans/vis.b.c/note", JSON_TYPE, null, "{\"id\":\"n-root\"}");
        assertThat(ancestor.statusCode()).isEqualTo(409);
        assertThat(problemCode(ancestor)).isEqualTo("already_exists");

        HttpResponse<String> descendant = send("POST", "/api/v1/plans/vis/note", JSON_TYPE, null, "{\"id\":\"n-bc\"}");
        assertThat(descendant.statusCode()).isEqualTo(409);
        assertThat(problemCode(descendant)).isEqualTo("already_exists");
    }

    @Test
    void plansNestOnlyUnderExistingParents() throws IOException, InterruptedException {
        HttpResponse<String> orphan = send("POST", "/api/v1/plans", JSON_TYPE, null, "{\"id\":\"vis.x.y\"}");
        assertThat(orphan.statusCode()).isEqualTo(404);

        HttpResponse<String> plan = send("GET", "/api/v1/plans/vis.b", null, null, null);
        assertThat(plan.statusCode()).isEqualTo(200);
        assertThat(JSON.readTree(plan.body()).get("id").stringValue()).isEqualTo("vis.b");
    }

    @Test
    void planWithContentsCannotBeDeletedAndCascadeNeedsAdmin() throws IOException, InterruptedException {
        HttpResponse<String> refused = send("DELETE", "/api/v1/plans/vis.b", null, null, null);
        assertThat(refused.statusCode()).isEqualTo(409);
        assertThat(problemCode(refused)).isEqualTo("plan_not_empty");

        // The cascade is covered by PlanCascadeTest; here it runs on a plan no other test in this context uses.
        ensurePlan("vis.gone");
        ensureNote("vis.gone", "n-gone");
        HttpResponse<String> cascade = send("DELETE", "/api/v1/plans/vis.gone?cascade=true", null, null, null);
        assertThat(cascade.statusCode()).isEqualTo(202);
    }

    @Test
    void emptyPlanIsDeleted() throws IOException, InterruptedException {
        HttpResponse<String> created = send("POST", "/api/v1/plans", JSON_TYPE, null, "{\"id\":\"vis.empty\"}");
        assertThat(created.statusCode()).isEqualTo(201);
        String location = created.headers().firstValue("Location").orElseThrow();
        assertThat(location).isEqualTo("/api/v1/plans/vis.empty");
        assertThat(send("GET", location, null, null, null).statusCode()).isEqualTo(200);

        assertThat(send("DELETE", "/api/v1/plans/vis.empty", null, null, null).statusCode())
                .isEqualTo(200);
        assertThat(send("GET", "/api/v1/plans/vis.empty", null, null, null).statusCode())
                .isEqualTo(404);
    }

    private void ensureNote(String plan, String id) throws IOException, InterruptedException {
        HttpResponse<String> created =
                send("POST", "/api/v1/plans/" + plan + "/note", JSON_TYPE, null, "{\"id\":\"" + id + "\"}");
        assertThat(created.statusCode()).isIn(201, 409);
    }

    private void assertVisible(String from, String id, String owner) throws IOException, InterruptedException {
        HttpResponse<String> response = send("GET", "/api/v1/plans/" + from + "/note/" + id, null, null, null);
        assertThat(response.statusCode()).as("%s sees %s", from, id).isEqualTo(200);
        assertThat(JSON.readTree(response.body()).get("plan").stringValue()).isEqualTo(owner);
    }

    private void assertHidden(String from, String id) throws IOException, InterruptedException {
        HttpResponse<String> response = send("GET", "/api/v1/plans/" + from + "/note/" + id, null, null, null);
        assertThat(response.statusCode()).as("%s must not see %s", from, id).isEqualTo(404);
    }

    private void assertInheritedConflict(HttpResponse<String> response, String owner) {
        assertThat(response.statusCode()).isEqualTo(409);
        assertThat(problemCode(response)).isEqualTo("inherited_object");
        assertThat(JSON.readTree(response.body()).get("owningPlan").stringValue())
                .isEqualTo(owner);
    }

    private Set<String> listedSubtreeIds(String plan) throws IOException, InterruptedException {
        HttpResponse<String> response = send("GET", "/api/v1/plans/" + plan + "/note?subtree=true", null, null, null);
        assertThat(response.statusCode()).isEqualTo(200);
        JsonNode items = JSON.readTree(response.body()).get("items");
        return StreamSupport.stream(items.spliterator(), false)
                .map(item -> item.get("id").stringValue())
                .collect(Collectors.toSet());
    }

    private Set<String> listedIds(String plan, boolean inherit) throws IOException, InterruptedException {
        HttpResponse<String> response =
                send("GET", "/api/v1/plans/" + plan + "/note?inherit=" + inherit, null, null, null);
        assertThat(response.statusCode()).isEqualTo(200);
        JsonNode items = JSON.readTree(response.body()).get("items");
        return StreamSupport.stream(items.spliterator(), false)
                .map(item -> item.get("id").stringValue())
                .collect(Collectors.toSet());
    }
}
