package org.taskplan.server.api;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse;
import java.net.http.HttpResponse.BodyHandlers;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import org.taskplan.server.TestDataDir;
import tools.jackson.databind.JsonNode;

/** The MCP endpoint at {@code /mcp}: authentication, the tool lists, tool calls over the REST API, and list changes. */
@SpringBootTest(webEnvironment = WebEnvironment.RANDOM_PORT)
class McpEndpointTest extends HttpApiTest {

    private static final HttpClient HTTP = HttpClient.newHttpClient();

    private HttpResponse<String> mcp(String body, String token, String query)
            throws java.io.IOException, InterruptedException {
        HttpRequest.Builder request = HttpRequest.newBuilder(
                        URI.create("http://localhost:" + port + "/mcp" + (query == null ? "" : "?" + query)))
                .header("Content-Type", "application/json")
                .header("Accept", "application/json, text/event-stream")
                .POST(BodyPublishers.ofString(body));
        if (token != null) {
            request.header("Authorization", "Bearer " + token);
        }
        return HTTP.send(request.build(), BodyHandlers.ofString());
    }

    private JsonNode rpc(String method, String params, String query) throws Exception {
        HttpResponse<String> response = mcp(
                "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"" + method + "\",\"params\":" + params + "}",
                TestDataDir.ADMIN_TOKEN,
                query);
        assertThat(response.statusCode()).isEqualTo(200);
        return JSON.readTree(response.body());
    }

    private Set<String> toolNames(String query) throws Exception {
        return rpc("tools/list", "{}", query)
                .at("/result/tools")
                .valueStream()
                .map(tool -> tool.path("name").stringValue())
                .collect(java.util.stream.Collectors.toSet());
    }

    @Test
    void requestsWithoutTokenAreRefused() throws Exception {
        HttpResponse<String> response = mcp("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"ping\"}", null, null);
        assertThat(response.statusCode()).isEqualTo(401);
        assertThat(response.headers().firstValue("WWW-Authenticate").orElse("")).isEqualTo("Bearer");
    }

    @Test
    void initializeAnnouncesToolsWithListChanged() throws Exception {
        JsonNode result = rpc(
                        "initialize",
                        "{\"protocolVersion\":\"2025-06-18\",\"capabilities\":{},"
                                + "\"clientInfo\":{\"name\":\"test\",\"version\":\"0\"}}",
                        null)
                .path("result");
        assertThat(result.path("protocolVersion").stringValue()).isEqualTo("2025-06-18");
        assertThat(result.at("/capabilities/tools/listChanged").asBoolean()).isTrue();
        assertThat(result.at("/serverInfo/name").stringValue()).isEqualTo("taskplan");
    }

    @Test
    void notificationsGetAcceptedWithoutBody() throws Exception {
        HttpResponse<String> response =
                mcp("{\"jsonrpc\":\"2.0\",\"method\":\"notifications/initialized\"}", TestDataDir.ADMIN_TOKEN, null);
        assertThat(response.statusCode()).isEqualTo(202);
        assertThat(response.body()).isEmpty();
    }

    @Test
    void defaultToolsetIsTheAgentSubsetAndAllIsEveryOperation() throws Exception {
        Set<String> agent = toolNames(null);
        assertThat(agent).contains("createTask", "getTask", "listTasks", "patchTask", "deleteTask", "createPlan");
        assertThat(agent).doesNotContain("replaceTask", "createRole", "listRoles", "createApiKey", "watchTypes");

        Set<String> all = toolNames("toolset=all");
        assertThat(all).contains("replaceTask", "createRole", "createApiKey", "createTask");
        assertThat(all).doesNotContain("watchTypes");

        assertThat(rpc("tools/list", "{}", "toolset=bogus")
                        .path("error")
                        .path("code")
                        .asInt())
                .isEqualTo(-32602);
    }

    @Test
    void toolSchemaMergesPathQueryAndBodyMembers() throws Exception {
        JsonNode tools = rpc("tools/list", "{}", null).at("/result/tools");
        JsonNode createPlan = find(tools, "createPlan");
        assertThat(createPlan.at("/inputSchema/properties/id/type").stringValue())
                .isEqualTo("string");
        assertThat(createPlan
                        .at("/inputSchema/required")
                        .valueStream()
                        .map(JsonNode::stringValue)
                        .toList())
                .containsExactly("id");

        JsonNode getTask = find(tools, "getTask");
        assertThat(getTask.at("/inputSchema/properties/plan").isObject()).isTrue();
        assertThat(getTask.at("/inputSchema/properties/id").isObject()).isTrue();
        assertThat(getTask.at("/inputSchema/required")
                        .valueStream()
                        .map(JsonNode::stringValue)
                        .toList())
                .containsExactlyInAnyOrder("plan", "id");

        JsonNode patchTask = find(tools, "patchTask");
        assertThat(patchTask.at("/inputSchema/properties/title/type").stringValue())
                .isEqualTo("string");
        assertThat(patchTask.at("/inputSchema/properties/watch").isMissingNode())
                .isTrue();
        assertThat(patchTask.at("/inputSchema/properties/plan").isObject()).isTrue();
    }

    @Test
    void toolCallsAreTheRestOperations() throws Exception {
        String plan = "mcp-" + UUID.randomUUID().toString().substring(0, 8);

        JsonNode created = callTool("createPlan", "{\"id\":\"" + plan + "\"}");
        assertThat(created.path("isError").asBoolean()).isFalse();
        assertThat(created.at("/structuredContent/id").stringValue()).isEqualTo(plan);

        JsonNode got = callTool("getPlan", "{\"plan\":\"" + plan + "\"}");
        assertThat(got.path("isError").asBoolean()).isFalse();
        assertThat(got.at("/structuredContent/id").stringValue()).isEqualTo(plan);
    }

    @Test
    void restErrorsBecomeToolErrorsWithTheProblemAndStatus() throws Exception {
        JsonNode missing = callTool("getPlan", "{\"plan\":\"mcp-no-such-plan-" + UUID.randomUUID() + "\"}");
        assertThat(missing.path("isError").asBoolean()).isTrue();
        assertThat(missing.at("/structuredContent/httpStatus").asInt()).isEqualTo(404);
        assertThat(missing.at("/structuredContent/problem/status").asInt()).isEqualTo(404);
    }

    @Test
    void missingRequiredArgumentIsAToolError() throws Exception {
        JsonNode result = callTool("getPlan", "{}");
        assertThat(result.path("isError").asBoolean()).isTrue();
        assertThat(result.at("/content/0/text").stringValue()).contains("missing argument: plan");
    }

    @Test
    void adminToolsAreNotCallableFromTheAgentToolset() throws Exception {
        JsonNode result = rpc("tools/call", "{\"name\":\"createRole\",\"arguments\":{\"id\":\"x\"}}", null)
                .path("error");
        assertThat(result.path("code").asInt()).isEqualTo(-32602);
    }

    @Test
    void typeRegistrationEmitsToolsListChanged() throws Exception {
        String type = "mcp-item-" + UUID.randomUUID().toString().substring(0, 6);
        HttpRequest stream = HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/mcp"))
                .header("Authorization", "Bearer " + TestDataDir.ADMIN_TOKEN)
                .header("Accept", "text/event-stream")
                .GET()
                .build();
        HttpResponse<Stream<String>> response = HTTP.send(stream, BodyHandlers.ofLines());
        assertThat(response.statusCode()).isEqualTo(200);
        try (Stream<String> lines = response.body()) {
            CompletableFuture<Boolean> seen = CompletableFuture.supplyAsync(
                    () -> lines.anyMatch(line -> line.contains("notifications/tools/list_changed")));
            ensureType("{\"id\":\"" + type + "\",\"idStrategy\":\"name\",\"scope\":\"plan\","
                    + "\"schema\":{\"type\":\"object\",\"properties\":{}}}");
            assertThat(seen.get(15, TimeUnit.SECONDS)).isTrue();
        } finally {
            send("DELETE", "/api/v1/plans/root/type/" + type, null, null, null);
        }
    }

    private JsonNode callTool(String name, String arguments) throws Exception {
        return rpc("tools/call", "{\"name\":\"" + name + "\",\"arguments\":" + arguments + "}", null)
                .path("result");
    }

    private static JsonNode find(JsonNode tools, String name) {
        List<JsonNode> matches = tools.valueStream()
                .filter(tool -> tool.path("name").stringValue().equals(name))
                .toList();
        assertThat(matches).hasSize(1);
        return matches.get(0);
    }
}
