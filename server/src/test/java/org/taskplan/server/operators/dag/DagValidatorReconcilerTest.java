package org.taskplan.server.operators.dag;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.taskplan.server.core.ListResult;
import org.taskplan.server.core.Resource;
import org.taskplan.server.core.ResourceKey;
import org.taskplan.server.operators.client.ApiClient;
import org.taskplan.server.operators.ready.DagIndex;
import org.taskplan.server.operators.ready.ReadyRules;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

class DagValidatorReconcilerTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final Instant T0 = Instant.parse("2026-12-22T10:00:00Z");
    private static final String ROOT = "acme";
    private static final String A = "2026-12-22:1";
    private static final String B = "2026-12-22:2";
    private static final String C = "2026-12-22:3";

    private final DagIndex index = new DagIndex();
    private final List<String> enqueued = new ArrayList<>();
    private final List<ObjectNode> comments = new ArrayList<>();
    private final List<ResourceKey> patched = new ArrayList<>();
    private DagValidatorReconciler reconciler;

    @BeforeEach
    void setUp() {
        reconciler = new DagValidatorReconciler(new FakeDagApi(), index, enqueued::add);
    }

    @Test
    void deletingBlockerFlagsDependantWithOneComment() {
        putTask(task(A, ROOT, "unstarted"));
        putTask(task(B, ROOT, "unstarted", A));
        reconcileAll(A, B);
        assertThat(dagError(B)).isNull();

        index.removeTask(A);
        reconcileAll(A, B);
        assertThat(dagError(B)).isEqualTo("dangling");
        assertThat(comments).hasSize(1);
        assertThat(comments.get(0).get("kind").stringValue()).isEqualTo("comment");
        assertThat(comments.get(0).get("task").stringValue()).isEqualTo(B);
        assertThat(comments.get(0).get("body").stringValue()).contains("blockedBy " + A + " does not exist");
    }

    @Test
    void resyncWritesNothingMoreForAnExistingIncident() {
        putTask(task(B, ROOT, "unstarted", A));
        reconcileAll(B);
        assertThat(comments).hasSize(1);
        int patches = patched.size();

        reconcileAll(B, B);
        assertThat(comments).hasSize(1);
        assertThat(patched).hasSize(patches);
    }

    @Test
    void fixingTheReferenceClearsTheLabelWithoutANewComment() {
        putTask(task(B, ROOT, "unstarted", A));
        reconcileAll(B);
        assertThat(dagError(B)).isEqualTo("dangling");

        putTask(task(A, ROOT, "unstarted"));
        reconcileAll(A, B);
        assertThat(dagError(B)).isNull();
        assertThat(comments).hasSize(1);
    }

    @Test
    void danglingBlockerKeepsReadyFalse() {
        putTask(task(B, ROOT, "unstarted", A));
        reconcileAll(B);
        assertThat(ReadyRules.evaluate(index.task(B).orElseThrow(), index, T0).ready())
                .isFalse();
    }

    @Test
    void taskWithDagErrorIsNeverReady() {
        ObjectNode body = JSON.createObjectNode().put("title", "t").put("status", "unstarted");
        index.putTask(new Resource(
                DagIndex.TASK_TYPE, ROOT, A, 1, T0, T0, "u", "u", Map.of(DagValidation.LABEL, "cycle"), null, body));
        assertThat(ReadyRules.evaluate(index.task(A).orElseThrow(), index, T0).ready())
                .isFalse();
    }

    @Test
    void cycleIsLabelledAndReachesTheOtherMembers() {
        putTask(task(A, ROOT, "unstarted", B));
        putTask(task(B, ROOT, "unstarted", C));
        putTask(task(C, ROOT, "unstarted", A));
        reconcileAll(A);
        assertThat(dagError(A)).isEqualTo("cycle");
        assertThat(enqueued).contains(B, C);
        assertThat(comments.get(0).get("body").stringValue()).contains("blockedBy cycle");
    }

    @Test
    void missingParentIsDangling() {
        putTask(withParent(B, ROOT, A));
        reconcileAll(B);
        assertThat(dagError(B)).isEqualTo("dangling");
        assertThat(comments.get(0).get("body").stringValue()).contains("parent " + A + " does not exist");
    }

    @Test
    void referenceToAnotherBranchIsNotVisible() {
        putTask(task(A, "acme.other", "unstarted"));
        putTask(task(B, "acme.web", "unstarted", A));
        reconcileAll(B);
        assertThat(dagError(B)).isEqualTo("dangling");
        assertThat(comments.get(0).get("body").stringValue()).contains("is not visible from plan acme.web");
    }

    @Test
    void referenceToAncestorPlanIsVisible() {
        putTask(task(A, ROOT, "unstarted"));
        putTask(task(B, "acme.web", "unstarted", A));
        reconcileAll(B);
        assertThat(dagError(B)).isNull();
        assertThat(comments).isEmpty();
    }

    private void reconcileAll(String... ids) {
        for (String id : ids) {
            reconciler.reconcile(id);
        }
    }

    private void putTask(Resource task) {
        index.putTask(task);
    }

    private String dagError(String id) {
        return index.task(id).orElseThrow().resource().labels().get(DagValidation.LABEL);
    }

    private static Resource task(String id, String plan, String status, String... blockedBy) {
        ObjectNode body =
                JSON.createObjectNode().put("title", "t").put("spec", "s").put("status", status);
        var array = body.putArray("blockedBy");
        for (String blocker : blockedBy) {
            array.add(blocker);
        }
        return new Resource(DagIndex.TASK_TYPE, plan, id, 1, T0, T0, "u", "u", Map.of(), null, body);
    }

    private static Resource withParent(String id, String plan, String parent) {
        ObjectNode body = JSON.createObjectNode()
                .put("title", "t")
                .put("status", "unstarted")
                .put("parent", parent);
        return new Resource(DagIndex.TASK_TYPE, plan, id, 1, T0, T0, "u", "u", Map.of(), null, body);
    }

    /** Applies label merge-patches to the index, as the informer would deliver them; records creates. */
    private final class FakeDagApi implements ApiClient {

        @Override
        public Resource patch(ResourceKey key, ObjectNode patch, Long expectedVersion) {
            patched.add(key);
            Resource current = index.task(key.id()).orElseThrow().resource();
            Map<String, String> labels = new HashMap<>(current.labels());
            var changes = patch.path("labels");
            changes.propertyNames().forEach(name -> {
                var value = changes.get(name);
                if (value.isNull()) {
                    labels.remove(name);
                } else {
                    labels.put(name, value.stringValue());
                }
            });
            Resource updated = new Resource(
                    current.type(),
                    current.plan(),
                    current.id(),
                    current.version() + 1,
                    current.createdTime(),
                    current.updatedTime(),
                    current.createdBy(),
                    current.updatedBy(),
                    labels,
                    null,
                    current.body());
            index.putTask(updated);
            return updated;
        }

        @Override
        public Resource create(String plan, String type, ObjectNode body) {
            assertThat(type).isEqualTo("comment");
            assertThat(plan)
                    .isEqualTo(index.task(body.get("task").stringValue())
                            .orElseThrow()
                            .resource()
                            .plan());
            comments.add(body);
            return null;
        }

        @Override
        public Resource get(ResourceKey key) {
            throw new UnsupportedOperationException();
        }

        @Override
        public ListResult list(ListOptions options) {
            throw new UnsupportedOperationException();
        }

        @Override
        public Resource delete(ResourceKey key, Long expectedVersion) {
            throw new UnsupportedOperationException();
        }

        @Override
        public ApiWatch watch(WatchOptions options) {
            throw new UnsupportedOperationException();
        }
    }
}
