package org.taskplan.server.api;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.net.http.HttpResponse;
import java.util.function.Predicate;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import org.springframework.test.annotation.DirtiesContext;
import tools.jackson.databind.JsonNode;

/**
 * Owner references, finalizers and the built-in garbage collector (PRD.md, Garbage collection).
 *
 * <p>Runs in a context of its own: {@code RbacApiTest} deletes every role binding of the context it shares, which would
 * take away the collector's role. Its context is therefore discarded before this class runs.
 */
@SpringBootTest(webEnvironment = WebEnvironment.RANDOM_PORT)
@DirtiesContext(classMode = DirtiesContext.ClassMode.BEFORE_CLASS)
class GarbageCollectionTest extends HttpApiTest {

    private static final String PLAN = "gc-a";
    private static final String FINALIZER = "test.taskplan/cleanup";

    @BeforeEach
    void setUp() throws IOException, InterruptedException {
        ensurePlan(PLAN);
    }

    private static String taskPath(String id) {
        return "/api/v1/plans/" + PLAN + "/task" + (id == null ? "" : "/" + id);
    }

    private static String commentPath(String id) {
        return "/api/v1/plans/" + PLAN + "/comment" + (id == null ? "" : "/" + id);
    }

    private static String leasePath(String id) {
        return "/api/v1/plans/" + PLAN + "/lease/" + id;
    }

    private String newTask(String extra) throws IOException, InterruptedException {
        return createDay(PLAN, "task", "{\"title\":\"t\",\"spec\":\"s\"" + extra + "}");
    }

    private HttpResponse<String> get(String path) throws IOException, InterruptedException {
        return send("GET", path, null, null, null);
    }

    /** Polls {@code path} until {@code condition} holds on its status code, or fails after a few seconds. */
    private HttpResponse<String> awaitStatus(String path, Predicate<Integer> condition)
            throws IOException, InterruptedException {
        HttpResponse<String> last = null;
        for (int i = 0; i < 100; i++) {
            last = get(path);
            if (condition.test(last.statusCode())) {
                return last;
            }
            Thread.sleep(100);
        }
        throw new AssertionError("condition not reached for " + path + ", last status " + last.statusCode());
    }

    @Test
    void deletingATaskDeletesItsCommentsAndItsLease() throws IOException, InterruptedException {
        String task = newTask("");
        String comment = createDay(PLAN, "comment", "{\"task\":\"" + task + "\",\"body\":\"note\"}");
        HttpResponse<String> lease = send(
                "POST",
                "/api/v1/plans/" + PLAN + "/lease",
                JSON_TYPE,
                null,
                "{\"id\":\"" + task + "\",\"resourceType\":\"task\",\"holder\":\"w1\",\"ttl\":\"PT5M\"}");
        assertThat(lease.statusCode()).as(lease.body()).isEqualTo(201);
        assertThat(JSON.readTree(get(commentPath(comment)).body())
                        .get("ownerReferences")
                        .get(0)
                        .get("id")
                        .stringValue())
                .isEqualTo(task);

        HttpResponse<String> deleted = send("DELETE", taskPath(task), null, null, null);
        assertThat(deleted.statusCode()).as(deleted.body()).isEqualTo(200);

        awaitStatus(taskPath(task), status -> status == 404);
        awaitStatus(commentPath(comment), status -> status == 404);
        awaitStatus(leasePath(task), status -> status == 404);
    }

    @Test
    void aFinalizerBlocksRemovalUntilItIsRemoved() throws IOException, InterruptedException {
        String task = newTask(",\"finalizers\":[\"" + FINALIZER + "\"]");

        HttpResponse<String> deleting = send("DELETE", taskPath(task), null, null, null);
        assertThat(deleting.statusCode()).as(deleting.body()).isEqualTo(202);
        assertThat(JSON.readTree(deleting.body()).get("deletionTime")).isNotNull();

        HttpResponse<String> stillThere = get(taskPath(task));
        assertThat(stillThere.statusCode()).isEqualTo(200);
        assertThat(JSON.readTree(stillThere.body()).get("deletionTime")).isNotNull();

        // A deleting object can lose finalizers, but not gain them.
        String etag = stillThere.headers().firstValue("ETag").orElseThrow();
        HttpResponse<String> added = send(
                "PATCH", taskPath(task), PATCH_TYPE, etag, "{\"finalizers\":[\"" + FINALIZER + "\",\"other.x/y\"]}");
        assertThat(added.statusCode()).as(added.body()).isEqualTo(422);
        assertThat(problemCode(added)).isEqualTo("deletion_in_progress");

        // Removing the last finalizer removes the object.
        HttpResponse<String> cleared = send("PATCH", taskPath(task), PATCH_TYPE, etag, "{\"finalizers\":[]}");
        assertThat(cleared.statusCode()).as(cleared.body()).isEqualTo(200);
        assertThat(get(taskPath(task)).statusCode()).isEqualTo(404);
    }

    @Test
    void aFinalizerChangeNeedsTheExpectedVersion() throws IOException, InterruptedException {
        String task = newTask(",\"finalizers\":[\"" + FINALIZER + "\"]");
        HttpResponse<String> response = send("PATCH", taskPath(task), PATCH_TYPE, null, "{\"finalizers\":[]}");
        assertThat(response.statusCode()).isEqualTo(400);
    }

    @Test
    void orphanPropagationKeepsTheDependents() throws IOException, InterruptedException {
        String task = newTask("");
        String comment = createDay(PLAN, "comment", "{\"task\":\"" + task + "\",\"body\":\"keep me\"}");

        HttpResponse<String> deleted = send("DELETE", taskPath(task) + "?propagation=orphan", null, null, null);
        assertThat(deleted.statusCode()).as(deleted.body()).isEqualTo(202);

        awaitStatus(taskPath(task), status -> status == 404);
        HttpResponse<String> orphan = awaitStatus(commentPath(comment), status -> status == 200);
        assertThat(JSON.readTree(orphan.body()).get("ownerReferences")).isNull();
    }

    @Test
    void defaultPropagationDeletesDependentsAfterTheOwnerIsRemoved() throws IOException, InterruptedException {
        String task = newTask(",\"finalizers\":[\"" + FINALIZER + "\"]");
        String comment = createDay(PLAN, "comment", "{\"task\":\"" + task + "\",\"body\":\"gone\"}");

        assertThat(send("DELETE", taskPath(task), null, null, null).statusCode())
                .isEqualTo(202);
        // The owner is still there while its finalizer is pending, so the dependent stays.
        assertThat(get(commentPath(comment)).statusCode()).isEqualTo(200);

        HttpResponse<String> current = get(taskPath(task));
        String etag = current.headers().firstValue("ETag").orElseThrow();
        assertThat(send("PATCH", taskPath(task), PATCH_TYPE, etag, "{\"finalizers\":[]}")
                        .statusCode())
                .isEqualTo(200);

        awaitStatus(commentPath(comment), status -> status == 404);
    }

    @Test
    void anOwnerThatDoesNotExistIsRejected() throws IOException, InterruptedException {
        HttpResponse<String> response = send(
                "POST",
                commentPath(null),
                JSON_TYPE,
                null,
                "{\"task\":\"2099-01-01:1\",\"body\":\"x\",\"ownerReferences\":[{\"type\":\"task\",\"id\":\"2099-01-01:1\"}]}");
        assertThat(response.statusCode()).as(response.body()).isEqualTo(422);
        assertThat(problemCode(response)).isEqualTo("dangling_owner");
    }

    @Test
    void anOwnerCycleIsRejected() throws IOException, InterruptedException {
        // The comment is owned by the task (built-in default), so making the comment the task's owner closes a cycle.
        String task = newTask("");
        String comment = createDay(PLAN, "comment", "{\"task\":\"" + task + "\",\"body\":\"owner\"}");
        String etag = get(taskPath(task)).headers().firstValue("ETag").orElseThrow();

        HttpResponse<String> response = send(
                "PATCH",
                taskPath(task),
                PATCH_TYPE,
                etag,
                "{\"ownerReferences\":[{\"type\":\"comment\",\"id\":\"" + comment + "\"}]}");
        assertThat(response.statusCode()).as(response.body()).isEqualTo(422);
        assertThat(problemCode(response)).isEqualTo("owner_cycle");
    }

    @Test
    void anUnknownPropagationIsRejected() throws IOException, InterruptedException {
        String task = newTask("");
        HttpResponse<String> response = send("DELETE", taskPath(task) + "?propagation=foreground", null, null, null);
        assertThat(response.statusCode()).isEqualTo(400);
        assertThat(get(taskPath(task)).statusCode()).isEqualTo(200);
    }

    @Test
    void ownerReferencesAndFinalizersRoundTrip() throws IOException, InterruptedException {
        String task = newTask(",\"finalizers\":[\"" + FINALIZER + "\"]");
        JsonNode stored = JSON.readTree(get(taskPath(task)).body());
        assertThat(stored.get("finalizers").get(0).stringValue()).isEqualTo(FINALIZER);
        assertThat(stored.get("deletionTime")).isNull();
    }
}
