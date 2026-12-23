package org.taskplan.server.mcp;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.taskplan.server.mcp.McpShortcuts.Api;
import org.taskplan.server.mcp.McpShortcuts.Reply;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * {@code update_task} against a task that another writer (such as the ready operator) changes between the read and the
 * PATCH. The interleaving is forced here, as it happens only at random with a running server.
 */
class McpUpdateTaskConflictTest {

    private static final JsonMapper JSON = JsonMapper.shared();

    /** A task whose version is bumped by someone else right after each of the first {@code races} reads. */
    private static final class RacedTask implements Api {

        private final List<String> preconditions = new ArrayList<>();
        private final List<String> patches = new ArrayList<>();
        private int races;
        private long version = 1;
        private int reads;

        RacedTask(int races) {
            this.races = races;
        }

        @Override
        public Reply send(
                String method,
                String path,
                java.util.Map<String, String> query,
                String contentType,
                String body,
                java.util.Map<String, String> headers) {
            if (method.equals("GET")) {
                reads++;
                ObjectNode task = JSON.createObjectNode().put("version", version);
                // The other writer of a race also adds a blocker, which the retry must keep.
                task.putArray("blockedBy").add("other-" + version);
                if (races > 0) {
                    races--;
                    version++;
                }
                return Reply.json(200, task);
            }
            String expected = headers.get("If-Match");
            preconditions.add(expected);
            patches.add(body);
            if (expected != null && !expected.equals("\"" + version + "\"")) {
                return Reply.json(409, JSON.createObjectNode().put("code", "version_conflict"));
            }
            return Reply.json(200, JSON.createObjectNode().put("version", ++version));
        }
    }

    private static Reply update(Api api, String extra) throws Exception {
        ObjectNode args = (ObjectNode) JSON.readTree("{\"id\":\"t\",\"addBlockedBy\":[\"new\"]" + extra + "}");
        return new McpShortcuts("root")
                .find("update_task")
                .orElseThrow()
                .handler()
                .run(api, args);
    }

    @Test
    void anOutdatedReadIsRepeatedAndTheListComputedAgain() throws Exception {
        RacedTask task = new RacedTask(2);

        assertThat(update(task, "").status()).isEqualTo(200);
        assertThat(task.preconditions).containsExactly("\"1\"", "\"2\"", "\"3\"");
        assertThat(task.patches.getLast()).isEqualTo("{\"blockedBy\":[\"other-3\",\"new\"]}");
    }

    @Test
    void theRetriesAreBounded() throws Exception {
        RacedTask task = new RacedTask(Integer.MAX_VALUE);

        assertThat(update(task, "").status()).isEqualTo(409);
        assertThat(task.reads).isEqualTo(McpShortcuts.MAX_UPDATE_ATTEMPTS);
    }

    @Test
    void aVersionOfTheCallerIsNotRetried() throws Exception {
        RacedTask task = new RacedTask(1);

        assertThat(update(task, ",\"version\":1").status()).isEqualTo(409);
        assertThat(task.preconditions).containsExactly("\"1\"");
    }
}
