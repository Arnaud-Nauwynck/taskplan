package org.taskplan.server.admission.builtin;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Clock;
import java.time.Instant;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.taskplan.server.admission.AdmissionRequest;
import org.taskplan.server.admission.AdmissionResponse;
import org.taskplan.server.core.ApiExceptions;
import org.taskplan.server.core.Resource;
import org.taskplan.server.core.ResourceStore;
import org.taskplan.server.store.memory.InMemoryResourceStore;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/** The {@code workspace-usage} built-in hook (PRD.md, Workspace access): the reader-writer table on {@code usage}. */
class WorkspaceUsageHookTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final String PLAN = "proj";
    private static final String WS = "host/repo/slot-1";
    private static final String RUN_A = "2026-12-22:1";
    private static final String RUN_B = "2026-12-22:2";
    private static final String RUN_C = "2026-12-22:3";

    private final WorkspaceUsageHook hook = new WorkspaceUsageHook();

    /** A workspace body with the given phase and usage. {@code readWrite} null means no writer. */
    private static ObjectNode workspace(String phase, String readWrite, String... readOnly) {
        ObjectNode ws = JSON.createObjectNode();
        ws.put("host", "host");
        ws.put("path", "/work/slot-1");
        ws.put("repository", "repo");
        ws.put("baseRef", "main");
        ws.putArray("executors").add("shell");
        ws.put("phase", phase);
        ws.put("lastHeartbeatTime", "2026-12-22T10:00:00Z");
        ObjectNode usage = ws.putObject("usage");
        if (readWrite == null) {
            usage.putNull("readWrite");
        } else {
            usage.put("readWrite", readWrite);
        }
        var readers = usage.putArray("readOnly");
        for (String run : readOnly) {
            readers.add(run);
        }
        return ws;
    }

    private AdmissionResponse review(ObjectNode old, ObjectNode object, AdmissionRequest.Verb verb) {
        return hook.review(new AdmissionRequest("uid", verb, "workspace", PLAN, WS, "alice", object, old, false));
    }

    private AdmissionResponse replace(ObjectNode old, ObjectNode object) {
        return review(old, object, AdmissionRequest.Verb.REPLACE);
    }

    private static void assertAllowed(AdmissionResponse response) {
        assertThat(response.allowed()).as(response.message()).isTrue();
    }

    private static void assertRefused(AdmissionResponse response, int status) {
        assertThat(response.allowed()).isFalse();
        assertThat(response.code()).isEqualTo(status);
    }

    // --- reader-writer table: new readWrite run -------------------------------------------------

    @Test
    void readWriteRunIsAdmittedOnIdleWorkspace() {
        assertAllowed(replace(workspace("idle", null), workspace("busy", RUN_A)));
    }

    @Test
    void readWriteRunWaitsWhileReadersArePresent() {
        assertRefused(replace(workspace("idle", null, RUN_B), workspace("busy", RUN_A, RUN_B)), 409);
    }

    @Test
    void readWriteRunWaitsWhileAnotherWriterIsPresent() {
        assertRefused(replace(workspace("busy", RUN_B), workspace("busy", RUN_A)), 409);
    }

    // --- reader-writer table: new readOnly run --------------------------------------------------

    @Test
    void readOnlyRunIsAdmittedOnIdleWorkspace() {
        assertAllowed(replace(workspace("idle", null), workspace("idle", null, RUN_B)));
    }

    @Test
    void readOnlyRunIsAdmittedAlongsideReaders() {
        assertAllowed(replace(workspace("idle", null, RUN_B), workspace("idle", null, RUN_B, RUN_C)));
    }

    @Test
    void readOnlyRunWaitsWhileWriterIsPresent() {
        assertRefused(replace(workspace("busy", RUN_A), workspace("busy", RUN_A, RUN_B)), 409);
    }

    // --- one writer, phase and release ----------------------------------------------------------

    @Test
    void sameWriterMayRenewItsOwnEntry() {
        assertAllowed(replace(workspace("busy", RUN_A), workspace("busy", RUN_A)));
    }

    @Test
    void writerReleaseIsAllowed() {
        assertAllowed(replace(workspace("busy", RUN_A), workspace("cleaning", null)));
    }

    @Test
    void readWriteSetRequiresBusyPhase() {
        assertRefused(replace(workspace("idle", null), workspace("idle", RUN_A)), 422);
    }

    @Test
    void phaseChangeWithoutUsageChangeIsAllowed() {
        assertAllowed(replace(workspace("idle", null), workspace("draining", null)));
    }

    @Test
    void createWithWriterAndNoReadersIsAllowed() {
        assertAllowed(review(null, workspace("busy", RUN_A), AdmissionRequest.Verb.CREATE));
    }

    @Test
    void otherTypesAreNotChecked() {
        ObjectNode task = workspace("idle", RUN_A, RUN_B);
        AdmissionResponse response = hook.review(new AdmissionRequest(
                "uid", AdmissionRequest.Verb.REPLACE, "task", PLAN, WS, "alice", task, null, false));
        assertAllowed(response);
    }

    // --- concurrency: the store's version precondition lets only one writer win ------------------

    @Test
    void concurrentAdmissionsWithSameVersionLetOnlyOneWriterWin() {
        ResourceStore store = new InMemoryResourceStore(Clock.systemUTC());
        Instant now = Instant.now();
        store.create(new Resource(
                "workspace", PLAN, WS, 0, now, now, "system", "system", Map.of(), null, workspace("idle", null)));

        Resource seen = store.get(new org.taskplan.server.core.ResourceKey("workspace", PLAN, WS))
                .orElseThrow();
        long expected = seen.version();
        // two writers both admitted against the same stored version
        ObjectNode writerA = workspace("busy", RUN_A);
        ObjectNode writerB = workspace("busy", RUN_B);
        assertAllowed(replace(seen.body(), writerA));
        assertAllowed(replace(seen.body(), writerB));

        store.update(
                new Resource("workspace", PLAN, WS, expected, now, now, "alice", "alice", Map.of(), null, writerA),
                expected);
        assertThatThrownBy(() -> store.update(
                        new Resource("workspace", PLAN, WS, expected, now, now, "bob", "bob", Map.of(), null, writerB),
                        expected))
                .isInstanceOf(ApiExceptions.VersionConflictException.class);

        // the loser re-reads, and the hook now refuses its write against the winner's usage
        Resource current = store.get(new org.taskplan.server.core.ResourceKey("workspace", PLAN, WS))
                .orElseThrow();
        assertRefused(replace(current.body(), writerB), 409);
    }
}
