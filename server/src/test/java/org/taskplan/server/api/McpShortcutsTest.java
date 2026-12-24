package org.taskplan.server.api;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse;
import java.net.http.HttpResponse.BodyHandlers;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import org.taskplan.server.TestDataDir;
import org.taskplan.server.core.Plans;
import org.taskplan.server.core.TypeCatalog;
import org.taskplan.server.operators.client.InProcessApiClient;
import org.taskplan.server.operators.ready.DagIndex;
import org.taskplan.server.operators.ready.ReadyLabelOperator;
import org.taskplan.server.security.Authorizer;
import org.taskplan.server.security.Principal;
import org.taskplan.server.watch.WatchHub;
import tools.jackson.databind.JsonNode;

/**
 * The task shortcut tools of {@code /mcp} (PRD.md, "MCP interface"): each one is a composition of REST calls, so these tests
 * check the resulting task, comment, lease and status states through the same tools.
 */
@SpringBootTest(webEnvironment = WebEnvironment.RANDOM_PORT)
class McpShortcutsTest extends HttpApiTest {

    private static final HttpClient HTTP = HttpClient.newHttpClient();

    private static final Set<String> SHORTCUTS = Set.of(
            "create_task",
            "update_task",
            "add_comment",
            "add_context",
            "close_task",
            "get_task",
            "get_task_context",
            "claim_task",
            "unclaim_task",
            "list_ready",
            "claim_next",
            "search_tasks",
            "get_graph");

    @Autowired
    ResourceController controller;

    @Autowired
    WatchHub hub;

    @Autowired
    Authorizer authorizer;

    @Autowired
    TypeCatalog types;

    @Autowired
    Plans plans;

    private String plan;
    private ReadyLabelOperator operator;

    /**
     * A fresh plan under {@code root}, with the ready-label operator running on it: the context-started operator does not
     * cover these sub-plans, so the test starts its own, as the sub-plan operator test does.
     */
    @BeforeEach
    void createPlanAndStartReadyOperator() throws Exception {
        plan = "root.mcp-sc-" + UUID.randomUUID().toString().substring(0, 8);
        JsonNode created = callTool("createPlan", "{\"id\":\"" + plan + "\"}");
        assertThat(created.path("isError").asBoolean()).isFalse();
        InProcessApiClient client = new InProcessApiClient(
                controller, hub, authorizer, types, plans, Principal.user(Authorizer.BREAK_GLASS_ADMIN));
        operator = new ReadyLabelOperator(client, new DagIndex(), Clock.systemUTC(), null);
        operator.start();
    }

    @AfterEach
    void stopReadyOperator() {
        if (operator != null) {
            operator.close();
        }
    }

    @Test
    void everyShortcutIsListedInTheAgentToolset() throws Exception {
        Set<String> agent = toolNames(null);
        assertThat(agent).containsAll(SHORTCUTS);
        assertThat(toolNames("toolset=all")).containsAll(SHORTCUTS);
    }

    @Test
    void createTaskAndGetTaskReadTheTaskWithItsCommentsAndLease() throws Exception {
        String id = createTask("first");
        assertThat(id).isNotBlank();

        JsonNode task = structured(callTool("get_task", "{\"plan\":\"" + plan + "\",\"id\":\"" + id + "\"}"));
        assertThat(task.at("/task/title").stringValue()).isEqualTo("first");
        assertThat(task.at("/comments").size()).isZero();
        assertThat(task.get("lease").isNull()).isTrue();
    }

    @Test
    void addCommentAndAddContextCreateCommentsOfTheirKind() throws Exception {
        String id = createTask("commented");
        assertThat(callTool("add_comment", args(id, "\"text\":\"hello\""))
                        .path("isError")
                        .asBoolean())
                .isFalse();
        assertThat(callTool("add_context", args(id, "\"text\":\"outputs\""))
                        .path("isError")
                        .asBoolean())
                .isFalse();

        JsonNode comments = structured(callTool("get_task", args(id, ""))).at("/comments");
        assertThat(comments.size()).isEqualTo(2);
        assertThat(comments.valueStream().map(c -> c.path("kind").stringValue()).collect(Collectors.toSet()))
                .containsExactlyInAnyOrder("comment", "context");
    }

    @Test
    void updateTaskMergesFieldsAndEditsBlockedBy() throws Exception {
        String blocker = createTask("blocker");
        String id = createTask("dependant");

        JsonNode updated = callTool(
                "update_task",
                "{\"plan\":\"" + plan + "\",\"id\":\"" + id + "\",\"fields\":{\"title\":\"renamed\"},"
                        + "\"addBlockedBy\":[\"" + blocker + "\"]}");
        assertThat(updated.path("isError").asBoolean()).isFalse();
        JsonNode task = structured(callTool("get_task", args(id, ""))).at("/task");
        assertThat(task.path("title").stringValue()).isEqualTo("renamed");
        assertThat(task.path("blockedBy")
                        .valueStream()
                        .map(JsonNode::stringValue)
                        .toList())
                .containsExactly(blocker);
    }

    @Test
    void claimTaskTakesTheLeaseAndStartsAndUnclaimReleasesIt() throws Exception {
        String id = createTask("claimable");

        JsonNode claimed = callTool("claim_task", args(id, "\"agent\":\"alpha\""));
        assertThat(claimed.path("isError").asBoolean()).isFalse();
        JsonNode lease = structured(claimed);
        assertThat(lease.path("holder").stringValue()).isNotBlank();

        JsonNode state = structured(callTool("get_task", args(id, "")));
        assertThat(state.at("/task/status").stringValue()).isEqualTo("started");
        assertThat(state.get("lease").isNull()).isFalse();

        JsonNode second = callTool("claim_task", args(id, ""));
        assertThat(second.path("isError").asBoolean()).isTrue();
        assertThat(second.at("/structuredContent/httpStatus").asInt()).isEqualTo(409);
        assertThat(second.at("/structuredContent/problem/lease/holder").isMissingNode())
                .isFalse();

        assertThat(callTool("unclaim_task", args(id, "")).path("isError").asBoolean())
                .isFalse();
        JsonNode released = structured(callTool("get_task", args(id, "")));
        assertThat(released.at("/task/status").stringValue()).isEqualTo("unstarted");
        assertThat(released.get("lease").isNull()).isTrue();
    }

    @Test
    void closeTaskCompletesItAndReportsTheDependantsItUnblocked() throws Exception {
        String first = createTask("upstream");
        JsonNode created = callTool(
                "create_task",
                "{\"plan\":\"" + plan + "\",\"title\":\"downstream\",\"blockedBy\":[\"" + first + "\"]}");
        assertThat(created.path("isError").asBoolean()).as(created.toString()).isFalse();
        String second = structured(created).path("id").stringValue();
        assertThat(callTool("claim_task", args(first, "")).path("isError").asBoolean())
                .isFalse();

        JsonNode closed = callTool(
                "close_task", args(first, "\"reason\":\"done\",\"summary\":\"built it\",\"files\":[\"src/a.java\"]"));
        assertThat(closed.path("isError").asBoolean()).isFalse();
        JsonNode result = structured(closed);
        assertThat(result.at("/task/status").stringValue()).isEqualTo("completed");
        assertThat(result.at("/newlyUnblocked")
                        .valueStream()
                        .map(JsonNode::stringValue)
                        .toList())
                .containsExactly(second);
        assertThat(structured(callTool("get_task", args(first, "")))
                        .get("lease")
                        .isNull())
                .isTrue();
    }

    @Test
    void closeWithoutAReasonOrSummaryIsAToolError() throws Exception {
        String id = createTask("incomplete");
        JsonNode result = callTool("close_task", args(id, "\"reason\":\"done\""));
        assertThat(result.path("isError").asBoolean()).isTrue();
        assertThat(result.at("/structuredContent/httpStatus").asInt()).isEqualTo(400);
        assertThat(result.at("/content/0/text").stringValue()).contains("missing argument: summary");
    }

    @Test
    void listReadyAndClaimNextTakeOnlyReadyTasks() throws Exception {
        String id = createTask("ready-one");
        awaitReady(1);

        JsonNode ready = structured(callTool("list_ready", ownTasks("")));
        assertThat(ready.at("/items")
                        .valueStream()
                        .map(t -> t.path("id").stringValue())
                        .toList())
                .contains(id);

        JsonNode claimed = structured(callTool("claim_next", ownTasks("\"agent\":\"beta\"")));
        assertThat(claimed.path("id").asString()).as(claimed.toString()).isEqualTo(id);
        assertThat(claimed.path("status").stringValue()).isEqualTo("started");
    }

    @Test
    void listReadyAndClaimNextReadPastPagesOfRunnerTasks() throws Exception {
        // the label keeps out the ready tasks of the root plan, which a list of a sub-plan inherits
        String labels = "\"labels\":{\"run\":\"" + plan + "\"}";
        for (int i = 0; i < 5; i++) {
            String runner = "\"priority\":0,\"shellCommand\":\"true\",\"workspaceSelector\":{\"pool\":\"gpu\"}";
            createDay(plan, "task", "{\"title\":\"runner\",\"spec\":\"s\"," + labels + "," + runner + "}");
        }
        String id = createDay(plan, "task", "{\"title\":\"agent\",\"spec\":\"s\",\"priority\":1," + labels + "}");
        String all = "/api/v1/plans/" + plan + "/task?labelSelector=ready%3Dtrue%2Crun%3D" + plan;
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        while (JSON.readTree(send("GET", all, null, null, null).body())
                        .path("items")
                        .size()
                < 6) {
            assertThat(System.nanoTime()).as("six ready tasks").isLessThan(deadline);
            Thread.sleep(100);
        }

        JsonNode ready = structured(callTool("list_ready", "{\"plan\":\"" + plan + "\",\"limit\":2," + labels + "}"));
        assertThat(ready.at("/items")
                        .valueStream()
                        .map(t -> t.path("id").stringValue())
                        .toList())
                .containsExactly(id);

        JsonNode claimed =
                structured(callTool("claim_next", "{\"plan\":\"" + plan + "\",\"agent\":\"beta\"," + labels + "}"));
        assertThat(claimed.path("id").asString()).as(claimed.toString()).isEqualTo(id);
    }

    @Test
    void shortcutsFromASubPlanWriteAnInheritedTaskThroughItsOwnPlan() throws Exception {
        String sub = plan + ".s";
        assertThat(callTool("createPlan", "{\"id\":\"" + sub + "\"}")
                        .path("isError")
                        .asBoolean())
                .isFalse();
        // the label keeps out the ready tasks of the root plan, which a list of a sub-plan inherits
        String labels = "\"labels\":{\"run\":\"" + plan + "\"}";
        String id = createDay(plan, "task", "{\"title\":\"parent's\",\"spec\":\"s\"," + labels + "}");
        String inSub = "{\"plan\":\"" + sub + "\"," + labels + "}";
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        while (structured(callTool("list_ready", inSub)).path("items").isEmpty()) {
            assertThat(System.nanoTime()).as("a ready task").isLessThan(deadline);
            Thread.sleep(100);
        }
        String args = "{\"plan\":\"" + sub + "\",\"id\":\"" + id + "\"}";

        // the raw API refuses a lease of the parent's task in the sub-plan, and names the plan to claim it in
        HttpResponse<String> refused = send(
                "POST",
                "/api/v1/plans/" + sub + "/lease",
                JSON_TYPE,
                null,
                "{\"id\":\"" + id + "\",\"resourceType\":\"task\"}");
        assertThat(refused.statusCode()).as(refused.body()).isEqualTo(409);
        assertThat(problemCode(refused)).isEqualTo("inherited_object");
        assertThat(refused.body()).contains("\"owningPlan\":\"" + plan + "\"");

        JsonNode next = structured(callTool("claim_next", inSub));
        assertThat(next.path("id").asString()).as(next.toString()).isEqualTo(id);
        assertThat(next.path("plan").stringValue()).isEqualTo(plan);
        assertThat(structured(callTool("get_task", args)).at("/lease/plan").stringValue())
                .isEqualTo(plan);
        structured(callTool("unclaim_task", args));
        assertThat(structured(callTool("get_task", args)).get("lease").isNull()).isTrue();

        assertThat(structured(callTool("claim_task", args)).path("plan").stringValue())
                .isEqualTo(plan);
        structured(callTool(
                "update_task",
                "{\"plan\":\"" + sub + "\",\"id\":\"" + id
                        + "\",\"fields\":{\"title\":\"renamed\"},\"comment\":\"from below\"}"));
        structured(callTool(
                "close_task",
                "{\"plan\":\"" + sub + "\",\"id\":\"" + id
                        + "\",\"reason\":\"done\",\"summary\":\"built\",\"files\":[\"a\"],\"comment\":\"closed\"}"));

        // read from the owning plan, which does not see anything the sub-plan would have kept
        JsonNode state = structured(callTool("get_task", args(id, "")));
        assertThat(state.at("/task/title").stringValue()).isEqualTo("renamed");
        assertThat(state.at("/task/status").stringValue()).isEqualTo("completed");
        assertThat(state.at("/comments").size()).isEqualTo(2);
        assertThat(state.get("lease").isNull()).isTrue();
    }

    /**
     * Several agents calling {@code claim_next} at once must never lease the same task: the lease is the lock, so each
     * ready task is claimed by at most one caller and every other caller gets {@code claimed: null}.
     */
    @Test
    void concurrentClaimNextNeverClaimsTheSameTaskTwice() throws Exception {
        int tasks = 3;
        int callers = 8;
        for (int i = 0; i < tasks; i++) {
            createTask("contended-" + i);
        }
        awaitReady(tasks);

        ExecutorService pool = Executors.newFixedThreadPool(callers);
        try {
            List<Callable<JsonNode>> calls = new ArrayList<>();
            for (int i = 0; i < callers; i++) {
                String agent = "agent-" + i;
                calls.add(() -> structured(callTool("claim_next", ownTasks("\"agent\":\"" + agent + "\""))));
            }
            List<String> claimedIds = new ArrayList<>();
            for (Future<JsonNode> future : pool.invokeAll(calls)) {
                JsonNode result = future.get(60, TimeUnit.SECONDS);
                if (!result.path("claimed").isNull()) {
                    claimedIds.add(result.path("id").stringValue());
                }
            }
            assertThat(claimedIds).hasSize(tasks);
            assertThat(claimedIds.stream().distinct().count()).isEqualTo(tasks);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void claimNextReportsNothingWhenNothingIsReady() throws Exception {
        JsonNode result = structured(callTool("claim_next", "{\"plan\":\"" + plan + "\",\"labels\":{\"none\":\"x\"}}"));
        assertThat(result.get("claimed").isNull()).isTrue();
    }

    @Test
    void contextGraphAndSearchAreReads() throws Exception {
        String id = createTask("searchable needle");

        assertThat(callTool("get_task_context", args(id, "")).path("isError").asBoolean())
                .isFalse();
        assertThat(callTool("get_graph", "{\"plan\":\"" + plan + "\"}")
                        .path("isError")
                        .asBoolean())
                .isFalse();

        JsonNode found = structured(callTool("search_tasks", "{\"plan\":\"" + plan + "\",\"q\":\"needle\"}"));
        assertThat(found.at("/items")
                        .valueStream()
                        .map(t -> t.path("id").stringValue())
                        .toList())
                .contains(id);
    }

    @Test
    void invalidArgumentsAreToolErrorsWithStatus400() throws Exception {
        JsonNode missing = callTool("create_task", "{\"plan\":\"" + plan + "\"}");
        assertThat(missing.path("isError").asBoolean()).isTrue();
        assertThat(missing.at("/structuredContent/httpStatus").asInt()).isEqualTo(400);

        JsonNode badTtl = callTool("claim_task", args(createTask("ttl"), "\"ttl\":\"soon\""));
        assertThat(badTtl.path("isError").asBoolean()).isTrue();
        assertThat(badTtl.at("/content/0/text").stringValue()).contains("ttl");
    }

    /** Creates a task of the test plan and returns its id. */
    private String createTask(String title) throws Exception {
        JsonNode created = callTool("create_task", ownTasks("\"title\":\"" + title + "\""));
        assertThat(created.path("isError").asBoolean()).as(created.toString()).isFalse();
        return structured(created).path("id").stringValue();
    }

    /** Polls {@code list_ready} until at least {@code count} tasks are ready (the ready operator sets the label). */
    private void awaitReady(int count) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        int seen = 0;
        while (System.nanoTime() < deadline) {
            seen = structured(callTool("list_ready", ownTasks("")))
                    .path("items")
                    .size();
            if (seen >= count) {
                return;
            }
            Thread.sleep(100);
        }
        throw new AssertionError("expected " + count + " ready tasks, saw " + seen);
    }

    /**
     * The arguments of a call on the test plan restricted to its own tasks by their label (with {@code extra} members
     * appended): a sub-plan inherits, and may claim, the ready tasks that other test classes leave in the root plan.
     */
    private String ownTasks(String extra) {
        return "{\"plan\":\"" + plan + "\",\"labels\":{\"run\":\"" + plan + "\"}" + (extra.isEmpty() ? "" : "," + extra)
                + "}";
    }

    /** The arguments of a call on task {@code id} of the test plan, with {@code extra} members appended. */
    private String args(String id, String extra) {
        return "{\"plan\":\"" + plan + "\",\"id\":\"" + id + "\"" + (extra.isEmpty() ? "" : "," + extra) + "}";
    }

    private JsonNode callTool(String name, String arguments) throws Exception {
        return rpc("tools/call", "{\"name\":\"" + name + "\",\"arguments\":" + arguments + "}", null)
                .path("result");
    }

    private static JsonNode structured(JsonNode result) {
        assertThat(result.path("isError").asBoolean()).as(result.toString()).isFalse();
        return result.path("structuredContent");
    }

    private Set<String> toolNames(String query) throws Exception {
        return rpc("tools/list", "{}", query)
                .at("/result/tools")
                .valueStream()
                .map(tool -> tool.path("name").stringValue())
                .collect(Collectors.toSet());
    }

    private JsonNode rpc(String method, String params, String query) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(
                        URI.create("http://localhost:" + port + "/mcp" + (query == null ? "" : "?" + query)))
                .header("Content-Type", "application/json")
                .header("Accept", "application/json")
                .header("Authorization", "Bearer " + TestDataDir.ADMIN_TOKEN)
                .POST(BodyPublishers.ofString(
                        "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"" + method + "\",\"params\":" + params + "}"))
                .build();
        HttpResponse<String> response = HTTP.send(request, BodyHandlers.ofString());
        assertThat(response.statusCode()).isEqualTo(200);
        return JSON.readTree(response.body());
    }
}
