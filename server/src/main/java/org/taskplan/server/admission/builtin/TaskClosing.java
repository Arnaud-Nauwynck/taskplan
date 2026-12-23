package org.taskplan.server.admission.builtin;

import java.util.Objects;
import org.taskplan.server.admission.AdmissionRequest;
import tools.jackson.databind.JsonNode;

/** What the close rules of the {@code task} type share: when a write closes a task, and what a closed task reads. */
final class TaskClosing {

    private TaskClosing() {}

    /** Whether a task body is in a closed state ({@code completed} or {@code canceled}). */
    static boolean isClosed(JsonNode task) {
        String status = text(task, "status");
        return "completed".equals(status) || "canceled".equals(status);
    }

    /**
     * Whether the write must satisfy a close rule: the task ends up closed and either it was open before, or a field the
     * rule reads changed. A closed task that is patched in some other field is not checked again, so legacy data and
     * unrelated edits keep working.
     */
    static boolean checks(AdmissionRequest request, String... fields) {
        JsonNode task = request.object();
        if (task == null || !isClosed(task)) {
            return false;
        }
        JsonNode old = request.oldObject();
        if (old == null || !isClosed(old)) {
            return true;
        }
        for (String field : fields) {
            if (!Objects.equals(task.get(field), old.get(field))) {
                return true;
            }
        }
        return false;
    }

    /** The text of a string field, or null when it is missing, null or not a string. */
    static String text(JsonNode node, String field) {
        JsonNode value = node == null ? null : node.get(field);
        return value == null || !value.isString() ? null : value.stringValue();
    }

    /** Whether a string field is missing, null, not a string or blank. */
    static boolean blank(JsonNode node, String field) {
        String value = text(node, field);
        return value == null || value.isBlank();
    }

    /** The status of a task body, for messages. */
    static String statusOf(JsonNode task) {
        return text(task, "status");
    }
}
