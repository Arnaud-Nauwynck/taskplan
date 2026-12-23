package org.taskplan.server.operators.dag;

import java.util.Objects;
import java.util.Optional;
import java.util.function.Consumer;
import org.taskplan.server.core.Resource;
import org.taskplan.server.core.ResourceKey;
import org.taskplan.server.operators.client.ApiClient;
import org.taskplan.server.operators.dag.DagValidation.Finding;
import org.taskplan.server.operators.ready.DagIndex;
import org.taskplan.server.operators.ready.DagIndex.TaskNode;
import org.taskplan.server.operators.reconcile.Reconciler;
import org.taskplan.server.operators.reconcile.Result;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * Brings the {@code dagError} label of one task (key: its id) to its computed value (see {@link DagValidation}).
 *
 * <p>When the label changes to a value, the reconciler appends one comment, {@code kind: comment}, by the {@code system:dag}
 * principal, that explains the problem. The label is patched before the comment is created, so a resync that finds the label
 * already set writes nothing, and no incident is commented twice. The label is cleared when the problem is fixed.
 *
 * <p>Only the label is written; the other labels, such as {@code ready}, are kept by the merge-patch.
 */
public final class DagValidatorReconciler implements Reconciler<String> {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final ApiClient api;
    private final DagIndex index;
    private final Consumer<String> enqueue;

    /**
     * @param api the client, running as the {@code system:dag} principal
     * @param index the index the checks read
     * @param enqueue re-queues a key; used to reach the other members of a newly found cycle, which the index event of this
     *     task does not reach
     */
    public DagValidatorReconciler(ApiClient api, DagIndex index, Consumer<String> enqueue) {
        this.api = api;
        this.index = index;
        this.enqueue = enqueue;
    }

    @Override
    public Result reconcile(String taskId) {
        Optional<TaskNode> found = index.task(taskId);
        if (found.isEmpty()) {
            return Result.done();
        }
        TaskNode node = found.get();
        Resource task = node.resource();
        Finding finding = DagValidation.check(node, index);
        String wanted = finding == null ? null : finding.kind();
        String current = task.labels().get(DagValidation.LABEL);
        if (Objects.equals(wanted, current)) {
            return Result.done();
        }

        ObjectNode labels = JSON.createObjectNode();
        if (wanted == null) {
            labels.putNull(DagValidation.LABEL);
        } else {
            labels.put(DagValidation.LABEL, wanted);
        }
        ObjectNode patch = JSON.createObjectNode();
        patch.set("labels", labels);
        api.patch(ResourceKey.of(task), patch, null);

        if (finding != null) {
            ObjectNode comment = JSON.createObjectNode();
            comment.put("task", task.id());
            comment.put("kind", "comment");
            comment.put("body", DagValidation.LABEL + "=" + wanted + ": " + finding.message());
            api.create(task.plan(), "comment", comment);
            if (DagValidation.CYCLE.equals(wanted)) {
                for (String member : finding.cycle()) {
                    if (!member.equals(task.id())) {
                        enqueue.accept(member);
                    }
                }
            }
        }
        return Result.done();
    }
}
