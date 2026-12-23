package org.taskplan.server.admission.builtin;

import org.taskplan.server.admission.AdmissionHook;
import org.taskplan.server.admission.AdmissionRequest;
import org.taskplan.server.admission.AdmissionResponse;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * Built-in hook {@code comment-task-label} (PRD.md, Built-in type: comment): a mutating hook on {@code comment} writes. It
 * sets {@code labels.task} from the {@code task} field, so {@code labelSelector=task=<id>} lists a task's comments, and
 * defaults {@code kind} to {@code comment} when the client leaves it out. The label always follows {@code task}, so a
 * client-supplied label cannot point a comment at another task.
 */
public final class CommentTaskLabelHook implements AdmissionHook {

    /** Name the resource naming this hook uses ({@code builtin: comment-task-label}). */
    public static final String NAME = "comment-task-label";

    /** Type this hook applies to. */
    static final String COMMENT_TYPE = "comment";

    /** Label key carrying the task id. */
    static final String TASK_LABEL = "task";

    /** Kind given to a comment that does not name one. */
    static final String DEFAULT_KIND = "comment";

    private static final JsonMapper JSON = JsonMapper.builder().build();

    @Override
    public String name() {
        return NAME;
    }

    @Override
    public Phase phase() {
        return Phase.MUTATING;
    }

    @Override
    public AdmissionResponse review(AdmissionRequest request) {
        if (!COMMENT_TYPE.equals(request.type()) || request.object() == null) {
            return AdmissionResponse.allow();
        }
        JsonNode object = request.object();
        ArrayNode patch = JSON.createArrayNode();
        JsonNode kind = object.get("kind");
        if (kind == null || kind.isNull()) {
            patch.addObject().put("op", "add").put("path", "/kind").put("value", DEFAULT_KIND);
        }
        JsonNode task = object.get("task");
        if (task != null && task.isString()) {
            JsonNode labels = object.get("labels");
            if (labels != null && labels.isObject()) {
                addOp(patch, "/labels/" + TASK_LABEL, task);
            } else {
                ObjectNode value = JSON.createObjectNode();
                value.set(TASK_LABEL, task);
                addOp(patch, "/labels", value);
            }
        }
        return patch.isEmpty() ? AdmissionResponse.allow() : AdmissionResponse.allow(patch);
    }

    private static void addOp(ArrayNode patch, String path, JsonNode value) {
        ObjectNode op = patch.addObject();
        op.put("op", "add");
        op.put("path", path);
        op.set("value", value);
    }
}
