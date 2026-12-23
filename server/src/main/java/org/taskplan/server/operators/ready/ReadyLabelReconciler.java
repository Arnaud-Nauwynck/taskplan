package org.taskplan.server.operators.ready;

import java.time.Clock;
import java.util.Map;
import java.util.Optional;
import org.taskplan.server.core.Resource;
import org.taskplan.server.core.ResourceKey;
import org.taskplan.server.operators.client.ApiClient;
import org.taskplan.server.operators.ready.DagIndex.TaskNode;
import org.taskplan.server.operators.reconcile.Reconciler;
import org.taskplan.server.operators.reconcile.Result;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * Brings the {@code ready} label of one task (key: its id) to its computed value (see {@link ReadyRules}).
 *
 * <p>It reads the index, never the API, and writes only the labels that differ from the cached task: a merge-patch of
 * {@code labels.ready} and {@code labels.blockedByCanceled}, without an If-Match precondition (PRD.md, Concurrency C10). An
 * absent {@code ready} label counts as {@code "false"}, so tasks that are not ready and have never been ready cause no
 * write. A task waiting for its {@code notBefore} returns a requeue for that instant.
 */
public final class ReadyLabelReconciler implements Reconciler<String> {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final ApiClient api;
    private final DagIndex index;
    private final Clock clock;

    /**
     * @param api the client, running as the ready operator's principal
     * @param index the index the computation reads
     * @param clock the time source for {@code notBefore} and lease expiry
     */
    public ReadyLabelReconciler(ApiClient api, DagIndex index, Clock clock) {
        this.api = api;
        this.index = index;
        this.clock = clock;
    }

    @Override
    public Result reconcile(String taskId) {
        Optional<TaskNode> found = index.task(taskId);
        if (found.isEmpty()) {
            return Result.done();
        }
        TaskNode node = found.get();
        Resource task = node.resource();
        ReadyRules.Decision decision = ReadyRules.evaluate(node, index, clock.instant());

        Map<String, String> labels = task.labels();
        String wantReady = decision.ready() ? "true" : "false";
        String currentReady = labels.getOrDefault(ReadyRules.READY_LABEL, "false");
        String currentBlocked = labels.get(ReadyRules.BLOCKED_BY_CANCELED_LABEL);

        ObjectNode patchLabels = JSON.createObjectNode();
        if (!wantReady.equals(currentReady)) {
            patchLabels.put(ReadyRules.READY_LABEL, wantReady);
        }
        if (decision.blockedByCanceled()) {
            if (!"true".equals(currentBlocked)) {
                patchLabels.put(ReadyRules.BLOCKED_BY_CANCELED_LABEL, "true");
            }
        } else if (currentBlocked != null) {
            patchLabels.putNull(ReadyRules.BLOCKED_BY_CANCELED_LABEL);
        }
        if (!patchLabels.isEmpty()) {
            ObjectNode patch = JSON.createObjectNode();
            patch.set("labels", patchLabels);
            api.patch(ResourceKey.of(task), patch, null);
        }
        if (!decision.wakeAfter().isZero()) {
            return Result.requeueAfter(decision.wakeAfter());
        }
        return Result.done();
    }
}
