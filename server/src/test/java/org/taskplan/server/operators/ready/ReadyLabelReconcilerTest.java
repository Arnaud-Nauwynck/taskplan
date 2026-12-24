package org.taskplan.server.operators.ready;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.taskplan.server.core.ListResult;
import org.taskplan.server.core.Resource;
import org.taskplan.server.core.ResourceKey;
import org.taskplan.server.core.TypeCatalog;
import org.taskplan.server.operators.client.ApiClient;
import org.taskplan.server.operators.reconcile.Result;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

class ReadyLabelReconcilerTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final Instant T0 = Instant.parse("2026-12-22T10:00:00Z");
    private static final String A = "2026-12-22:1";
    private static final String B = "2026-12-22:2";
    private static final String C = "2026-12-22:3";
    private static final String D = "2026-12-22:4";

    private final DagIndex index = new DagIndex();
    private final MutableClock clock = new MutableClock(T0);
    private final List<ResourceKey> patched = new ArrayList<>();
    private ReadyLabelReconciler reconciler;

    @BeforeEach
    void setUp() {
        ApiClient api = new FakeLabelApi();
        reconciler = new ReadyLabelReconciler(api, index, clock);
    }

    @Test
    void chainBecomesReadyStepByStepAndNoOpReconcilesWriteNothing() {
        putTask(task(A, "unstarted"));
        putTask(task(B, "unstarted", A));
        putTask(task(C, "unstarted", B));

        reconcileAll(A, B, C);

        assertThat(ready(A)).isTrue();
        assertThat(ready(B)).isFalse();
        assertThat(ready(C)).isFalse();
        assertThat(patched).containsExactly(key(A));

        patched.clear();
        reconcileAll(A, B, C);
        assertThat(patched).isEmpty();

        // completing A readies B; the dependants of A are reconciled as the informer would do
        putTask(update(A, "completed", null));
        reconcileAll(A, B);
        assertThat(ready(A)).isFalse();
        assertThat(ready(B)).isTrue();
        assertThat(ready(C)).isFalse();

        putTask(update(B, "completed", null));
        reconcileAll(B, C);
        assertThat(ready(C)).isTrue();
    }

    @Test
    void startedTaskUnderReviewIsNotReadyUntilSetBack() {
        for (String review : List.of("required", "approved")) {
            putTask(withReview(task(A, "started"), review));
            reconcileAll(A);
            assertThat(ready(A)).as(review).isFalse();
        }
        // a reviewer asking for a new attempt, or a first attempt of a task marked at creation
        putTask(withReview(task(A, "unstarted"), "required"));
        reconcileAll(A);
        assertThat(ready(A)).isTrue();
    }

    private static Resource withReview(Resource task, String review) {
        return new Resource(
                task.type(),
                task.plan(),
                task.id(),
                task.version(),
                T0,
                T0,
                "u",
                "u",
                Map.of("review", review),
                null,
                task.body());
    }

    @Test
    void claimRemovesReadyAndLeaseExpiryRestoresIt() {
        putTask(task(A, "unstarted"));
        reconcileAll(A);
        assertThat(ready(A)).isTrue();

        index.putLease(lease(A, T0.plus(Duration.ofMinutes(30))));
        reconcileAll(A);
        assertThat(ready(A)).isFalse();

        // the lease expires; the reaper deletes it, which reconciles the task
        clock.now = T0.plus(Duration.ofMinutes(31));
        index.removeLease(lease(A, T0.plus(Duration.ofMinutes(30))));
        reconcileAll(A);
        assertThat(ready(A)).isTrue();
    }

    @Test
    void startedTaskWithoutLiveLeaseIsReady() {
        putTask(task(A, "started"));
        reconcileAll(A);
        assertThat(ready(A)).isTrue();

        index.putLease(lease(A, T0.minus(Duration.ofSeconds(1))));
        reconcileAll(A);
        assertThat(ready(A)).isTrue();
    }

    @Test
    void reopenedBlockerRemovesReadyFromDependants() {
        putTask(task(A, "completed"));
        putTask(task(B, "unstarted", A));
        reconcileAll(A, B);
        assertThat(ready(B)).isTrue();

        putTask(update(A, "unstarted", null));
        reconcileAll(A, B);
        assertThat(ready(B)).isFalse();
    }

    @Test
    void canceledBlockerBlocksUnlessDuplicate() {
        putTask(withCloseReason(task(A, "canceled"), "wontdo"));
        putTask(task(B, "unstarted", A));
        reconcileAll(B);
        assertThat(ready(B)).isFalse();
        assertThat(label(B, ReadyRules.BLOCKED_BY_CANCELED_LABEL)).isEqualTo("true");

        putTask(update(A, "canceled", "duplicate"));
        reconcileAll(A, B);
        assertThat(ready(B)).isTrue();
        assertThat(label(B, ReadyRules.BLOCKED_BY_CANCELED_LABEL)).isNull();
    }

    @Test
    void danglingBlockerKeepsTaskNotReady() {
        putTask(task(D, "unstarted", "2026-12-22:99"));
        reconcileAll(D);
        assertThat(ready(D)).isFalse();
    }

    @Test
    void notBeforeDefersReadinessAndRequeuesUntilItPasses() {
        Instant later = T0.plus(Duration.ofMinutes(5));
        putTask(withNotBefore(task(A, "unstarted"), later));

        Result result = reconciler.reconcile(A);
        assertThat(ready(A)).isFalse();
        assertThat(result.requeueAfter()).isEqualTo(Duration.ofMinutes(5));

        clock.now = later;
        reconcileAll(A);
        assertThat(ready(A)).isTrue();
    }

    @Test
    void pastNotBeforeLeavesTaskReadyWithoutRequeue() {
        putTask(withNotBefore(task(A, "unstarted"), T0.minus(Duration.ofMinutes(5))));

        Result result = reconciler.reconcile(A);
        assertThat(ready(A)).isTrue();
        assertThat(result.requeueAfter()).isEqualTo(Duration.ZERO);
    }

    @Test
    void unreadableStoredNotBeforeKeepsTaskNotReadyWithoutRequeue() {
        Resource task = task(A, "unstarted");
        ObjectNode body = task.body();
        body.put("notBefore", "2026-13-45T10:00:00Z");
        putTask(new Resource(task.type(), task.plan(), A, 1, T0, T0, "u", "u", Map.of(), null, body));

        Result result = reconciler.reconcile(A);
        assertThat(ready(A)).isFalse();
        assertThat(result.requeueAfter()).isEqualTo(Duration.ZERO);
    }

    @Test
    void completedTaskIsNeverMarkedReady() {
        putTask(task(A, "completed"));
        reconcileAll(A);
        assertThat(patched).isEmpty();
    }

    private void reconcileAll(String... ids) {
        for (String id : ids) {
            reconciler.reconcile(id);
        }
    }

    private void putTask(Resource task) {
        index.putTask(task);
    }

    private boolean ready(String id) {
        return "true".equals(label(id, ReadyRules.READY_LABEL));
    }

    private String label(String id, String name) {
        return index.task(id).orElseThrow().resource().labels().get(name);
    }

    private ResourceKey key(String id) {
        return new ResourceKey(DagIndex.TASK_TYPE, TypeCatalog.ROOT_PLAN, id);
    }

    private static Resource task(String id, String status, String... blockedBy) {
        ObjectNode body =
                JSON.createObjectNode().put("title", "t").put("spec", "s").put("status", status);
        var array = body.putArray("blockedBy");
        for (String blocker : blockedBy) {
            array.add(blocker);
        }
        return new Resource(DagIndex.TASK_TYPE, TypeCatalog.ROOT_PLAN, id, 1, T0, T0, "u", "u", Map.of(), null, body);
    }

    /** The stored task {@code id} with another status and close reason; labels and other fields are kept. */
    private Resource update(String id, String status, String closeReason) {
        Resource current = index.task(id).orElseThrow().resource();
        ObjectNode body = current.body();
        body.put("status", status);
        if (closeReason != null) {
            body.put("closeReason", closeReason);
        }
        return new Resource(
                current.type(),
                current.plan(),
                current.id(),
                current.version() + 1,
                T0,
                T0,
                "u",
                "u",
                current.labels(),
                null,
                body);
    }

    private static Resource withCloseReason(Resource task, String closeReason) {
        ObjectNode body = task.body();
        body.put("closeReason", closeReason);
        return new Resource(
                task.type(), task.plan(), task.id(), task.version(), T0, T0, "u", "u", task.labels(), null, body);
    }

    private static Resource withNotBefore(Resource task, Instant notBefore) {
        ObjectNode body = task.body();
        body.put("notBefore", notBefore.toString());
        return new Resource(
                task.type(), task.plan(), task.id(), task.version(), T0, T0, "u", "u", task.labels(), null, body);
    }

    private static Resource lease(String taskId, Instant expireTime) {
        ObjectNode body =
                JSON.createObjectNode().put("resourceType", DagIndex.TASK_TYPE).put("holder", "agent");
        return new Resource(
                DagIndex.LEASE_TYPE, TypeCatalog.ROOT_PLAN, taskId, 1, T0, T0, "u", "u", Map.of(), expireTime, body);
    }

    /** Applies label merge-patches to the index, as the informer would deliver them. */
    private final class FakeLabelApi implements ApiClient {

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
        public Resource get(ResourceKey key) {
            throw new UnsupportedOperationException();
        }

        @Override
        public ListResult list(ListOptions options) {
            throw new UnsupportedOperationException();
        }

        @Override
        public Resource create(String plan, String type, ObjectNode body) {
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

    /** A clock whose instant the test moves. */
    private static final class MutableClock extends Clock {

        private Instant now;

        MutableClock(Instant now) {
            this.now = now;
        }

        @Override
        public java.time.ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(java.time.ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }
}
