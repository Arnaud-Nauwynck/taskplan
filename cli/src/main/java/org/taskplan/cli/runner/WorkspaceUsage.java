package org.taskplan.cli.runner;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import org.taskplan.client.Json;
import org.taskplan.client.api.ApiClient;
import org.taskplan.client.api.ApiException;
import org.taskplan.client.model.Resource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * Admission of runs on a workspace: the reader-writer lock held in {@code usage: {readWrite, readOnly}} (PRD.md, Workspace
 * access). Every change is a merge-patch with {@code If-Match} on the version that was read, so two concurrent admissions
 * cannot both win: the loser gets a 409, reads the workspace again and retries if its access mode is still compatible.
 *
 * <p>Runs are admitted on an {@code idle} workspace, read-only runs also next to each other. A read-write run needs the
 * workspace alone and sets it {@code busy}; when it is released the workspace goes to {@code cleaning}. Read-only runs never
 * change the phase. The entries of a runner that died are removed by the workspace health operator, or by the runner
 * itself when it is restarted first.
 *
 * <p>Thread safe: it holds no state besides the API client.
 */
public final class WorkspaceUsage {

    /** Bound on the compare-and-set attempts of one call: each 409 means that another write got in first. */
    static final int MAX_ATTEMPTS = 100;

    /** How a run uses the workspace, as {@code taskrun.access}. */
    public enum Access {
        READ_WRITE,
        READ_ONLY
    }

    /** The result of one admission. */
    public enum Admission {
        /** The run is in {@code usage}. */
        ADMITTED,
        /** Not compatible for now (other runs, or the workspace is not yet idle): try again later. */
        WAIT,
        /** The workspace is draining, broken or being deleted and takes no new run. */
        UNAVAILABLE
    }

    private final ApiClient api;
    private final String plan;

    public WorkspaceUsage(ApiClient api, String plan) {
        this.api = Objects.requireNonNull(api, "api");
        this.plan = Objects.requireNonNull(plan, "plan");
    }

    /**
     * Tries to add run {@code run} to the usage of the workspace, without waiting for other runs. A run already admitted with
     * this access is {@link Admission#ADMITTED} again.
     *
     * @throws ApiException when the server refuses for another reason than a concurrent write
     */
    public Admission tryAdmit(String workspace, String run, Access access) {
        Objects.requireNonNull(run, "run");
        Objects.requireNonNull(access, "access");
        for (int attempt = 0; attempt < MAX_ATTEMPTS; attempt++) {
            Resource current = api.get(plan, Runner.WORKSPACE, workspace);
            Usage usage = Usage.of(current);
            boolean held = access == Access.READ_WRITE
                    ? run.equals(usage.readWrite())
                    : usage.readOnly().contains(run);
            if (held) {
                return Admission.ADMITTED;
            }
            String phase = String.valueOf(current.additionalProperties().get("phase"));
            if (current.deletionTime() != null || phase.equals("draining") || phase.equals("broken")) {
                return Admission.UNAVAILABLE;
            }
            // A writer keeps the phase busy, so an idle phase is required by readers and writers alike.
            if (!phase.equals("idle")
                    || usage.readWrite() != null
                    || (access == Access.READ_WRITE && !usage.readOnly().isEmpty())) {
                return Admission.WAIT;
            }
            ObjectNode patch = Json.mapper().createObjectNode();
            if (access == Access.READ_WRITE) {
                patch.put("phase", "busy");
                patch.putObject("usage").put("readWrite", run);
            } else {
                List<String> readers = new ArrayList<>(usage.readOnly());
                readers.add(run);
                putReaders(patch, readers);
            }
            if (compareAndSet(workspace, patch, current.version())) {
                return Admission.ADMITTED;
            }
        }
        return Admission.WAIT;
    }

    /**
     * Waits until the run is admitted, asking again every {@code retryEvery}.
     *
     * @return false when the workspace is draining or broken
     * @throws InterruptedException when the waiting thread is interrupted
     */
    public boolean awaitAdmission(String workspace, String run, Access access, Duration retryEvery)
            throws InterruptedException {
        while (true) {
            Admission admission = tryAdmit(workspace, run, access);
            if (admission != Admission.WAIT) {
                return admission == Admission.ADMITTED;
            }
            Thread.sleep(retryEvery);
        }
    }

    /**
     * Removes run {@code run} from the usage of the workspace; does nothing when it is not there. Releasing the read-write run
     * of a {@code busy} workspace sets it to {@code cleaning}.
     *
     * @throws ApiException when the server refuses, or with status 409 when every attempt met a concurrent write
     */
    public void release(String workspace, String run) {
        Objects.requireNonNull(run, "run");
        for (int attempt = 0; attempt < MAX_ATTEMPTS; attempt++) {
            Resource current = api.get(plan, Runner.WORKSPACE, workspace);
            Usage usage = Usage.of(current);
            ObjectNode patch = Json.mapper().createObjectNode();
            if (run.equals(usage.readWrite())) {
                patch.putObject("usage").putNull("readWrite");
                if ("busy".equals(current.additionalProperties().get("phase"))) {
                    patch.put("phase", "cleaning");
                }
            } else if (usage.readOnly().contains(run)) {
                List<String> readers = new ArrayList<>(usage.readOnly());
                readers.remove(run);
                putReaders(patch, readers);
            } else {
                return;
            }
            if (compareAndSet(workspace, patch, current.version())) {
                return;
            }
        }
        throw new ApiException(409, "could not release run " + run + " of workspace " + workspace, "");
    }

    /** False on a 409: the workspace changed since it was read. */
    private boolean compareAndSet(String workspace, ObjectNode patch, long version) {
        try {
            api.patch(plan, Runner.WORKSPACE, workspace, patch, version);
            return true;
        } catch (ApiException e) {
            if (e.status() == 409) {
                return false;
            }
            throw e;
        }
    }

    private static void putReaders(ObjectNode patch, List<String> readers) {
        ArrayNode array = patch.putObject("usage").putArray("readOnly");
        readers.forEach(array::add);
    }

    private record Usage(String readWrite, List<String> readOnly) {

        static Usage of(Resource workspace) {
            JsonNode usage =
                    Json.mapper().valueToTree(workspace.additionalProperties().get("usage"));
            List<String> readers = new ArrayList<>();
            if (usage != null && usage.has("readOnly")) {
                usage.get("readOnly").forEach(n -> readers.add(n.asString()));
            }
            return new Usage(usage == null ? null : Json.text(usage.get("readWrite")), List.copyOf(readers));
        }
    }
}
