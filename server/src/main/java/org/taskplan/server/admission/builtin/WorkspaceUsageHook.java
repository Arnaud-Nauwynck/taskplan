package org.taskplan.server.admission.builtin;

import java.util.Objects;
import org.taskplan.server.admission.AdmissionHook;
import org.taskplan.server.admission.AdmissionRequest;
import org.taskplan.server.admission.AdmissionResponse;
import tools.jackson.databind.JsonNode;

/**
 * Built-in hook {@code workspace-usage} (PRD.md, built-in hook table and Workspace access): at most one read-write run holds a
 * workspace, and readers and a writer never coexist. The usage of a workspace is {@code usage: {readWrite, readOnly}}.
 *
 * <p>Rules, checked on every create, replace and patch that carries the workspace:
 * <ul>
 *   <li>a result with {@code readWrite} set and {@code readOnly} non-empty is refused with 409: a new read-write run waits
 *       while readers are present, and a new read-only run waits while a writer is present;</li>
 *   <li>a write that replaces an existing {@code readWrite} run by a different one is refused with 409: the writer must be
 *       released (set to {@code null}) before another takes it;</li>
 *   <li>{@code readWrite} set requires {@code phase: busy} (422): a read-write run sets the workspace to busy.</li>
 * </ul>
 * Two concurrent admissions that both read the same version cannot both commit: the store's optimistic concurrency
 * ({@code version} precondition) lets only one write win. Validating: it never changes the object.
 */
public final class WorkspaceUsageHook implements AdmissionHook {

    /** Name the resource naming this hook uses ({@code builtin: workspace-usage}). */
    public static final String NAME = "workspace-usage";

    /** Type this hook guards. */
    static final String WORKSPACE_TYPE = "workspace";

    @Override
    public String name() {
        return NAME;
    }

    @Override
    public Phase phase() {
        return Phase.VALIDATING;
    }

    @Override
    public AdmissionResponse review(AdmissionRequest request) {
        if (!WORKSPACE_TYPE.equals(request.type()) || request.object() == null) {
            return AdmissionResponse.allow();
        }
        JsonNode usage = request.object().get("usage");
        String readWrite = usage == null ? null : textOf(usage.get("readWrite"));
        boolean hasReaders = usage != null
                && usage.get("readOnly") != null
                && usage.get("readOnly").size() > 0;

        if (readWrite != null && hasReaders) {
            return AdmissionResponse.deny(
                    409,
                    "workspace '" + request.id() + "' cannot take read-write run '" + readWrite
                            + "' while read-only runs are present: wait for them to end");
        }
        String oldReadWrite = request.oldObject() == null || request.oldObject().get("usage") == null
                ? null
                : textOf(request.oldObject().get("usage").get("readWrite"));
        if (oldReadWrite != null && readWrite != null && !Objects.equals(oldReadWrite, readWrite)) {
            return AdmissionResponse.deny(
                    409,
                    "workspace '" + request.id() + "' is held by read-write run '" + oldReadWrite
                            + "'; release it before run '" + readWrite + "' takes it");
        }
        if (readWrite != null) {
            String phase = textOf(request.object().get("phase"));
            if (!"busy".equals(phase)) {
                return AdmissionResponse.deny(
                        422,
                        "usage.readWrite is set but phase is '" + phase
                                + "': a read-write run sets the workspace to busy");
            }
        }
        return AdmissionResponse.allow();
    }

    private static String textOf(JsonNode node) {
        return node == null || !node.isString() ? null : node.stringValue();
    }
}
