package org.taskplan.cli.cmd;

import static org.assertj.core.api.Assertions.assertThat;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.taskplan.cli.Main;
import org.taskplan.cli.client.ExitCodes;
import org.taskplan.client.Json;
import picocli.CommandLine;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * Export and import against a stateful fake server: the JSONL shape, the round trip into another plan with new ids and
 * rewritten references, the idempotent re-run, forward and dropped references, and the {@code --keep-ids} rule.
 */
class ImportExportTest {

    private HttpServer server;

    /** Every stored resource, across plans. */
    private final List<ObjectNode> store = new CopyOnWriteArrayList<>();

    /** Each request as {@code METHOD path?query body}. */
    private final List<String> requests = new CopyOnWriteArrayList<>();

    private int counter = 10;

    @TempDir
    Path tmp;

    @BeforeEach
    void startServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", this::handle);
        server.start();
    }

    @AfterEach
    void stopServer() {
        server.stop(0);
    }

    private void handle(HttpExchange exchange) throws IOException {
        String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        String query = exchange.getRequestURI().getRawQuery();
        requests.add(exchange.getRequestMethod() + " "
                + exchange.getRequestURI().getPath() + (query == null ? "" : "?" + query) + " " + body);
        Reply reply =
                route(exchange.getRequestMethod(), exchange.getRequestURI().getPath(), query, body);
        byte[] bytes = reply.body().getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(reply.status(), bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
        exchange.close();
    }

    private record Reply(int status, String body) {}

    private Reply route(String method, String path, String query, String body) {
        if (path.equals("/api/v1/plans")) {
            return new Reply(
                    200,
                    "{\"items\":[{\"id\":\"a\"},{\"id\":\"a.sub\"},{\"id\":\"b\"}],\"version\":1,\"continue\":null}");
        }
        String[] seg = path.split("/");
        if (seg.length < 6 || !"plans".equals(seg[3])) {
            return new Reply(404, "{}");
        }
        String plan = seg[4];
        String type = seg[5];
        String id = seg.length > 6 ? seg[6] : null;
        if (method.equals("GET") && id == null) {
            ObjectNode list = Json.mapper().createObjectNode();
            var items = list.putArray("items");
            for (ObjectNode resource : store) {
                if (resource.get("plan").asString().equals(plan)
                        && resource.get("type").asString().equals(type)
                        && matches(resource, selector(query))) {
                    items.add(resource);
                }
            }
            list.put("version", 1);
            list.putNull("continue");
            return new Reply(200, Json.write(list, false));
        }
        if (method.equals("GET")) {
            return find(plan, type, id)
                    .map(r -> new Reply(200, Json.write(r, false)))
                    .orElse(new Reply(404, "{}"));
        }
        if (method.equals("POST")) {
            ObjectNode request = (ObjectNode) Json.mapper().readTree(body);
            if (type.equals("comment") && !request.has("task")) {
                return new Reply(400, "{\"status\":400,\"code\":\"invalid\",\"detail\":\"task is required\"}");
            }
            String newId = request.has("id") ? request.get("id").asString() : "2026-12-22:" + (++counter);
            ObjectNode resource = toResource(type, plan, newId, request);
            store.add(resource);
            return new Reply(201, Json.write(resource, false));
        }
        if (method.equals("PATCH")) {
            ObjectNode resource = find(plan, type, id).orElse(null);
            if (resource == null) {
                return new Reply(404, "{}");
            }
            ObjectNode patch = (ObjectNode) Json.mapper().readTree(body);
            for (String name : patch.propertyNames()) {
                if (patch.get(name).isNull()) {
                    resource.remove(name);
                } else {
                    resource.set(name, patch.get(name));
                }
            }
            return new Reply(200, Json.write(resource, false));
        }
        return new Reply(405, "{}");
    }

    /** A stored resource: the envelope, then the body fields of {@code request}; labels move to the envelope. */
    private static ObjectNode toResource(String type, String plan, String id, ObjectNode request) {
        ObjectNode resource = request.deepCopy();
        JsonNode labels = resource.remove("labels");
        resource.put("type", type);
        resource.put("plan", plan);
        resource.put("id", id);
        resource.put("createdTime", "2026-12-22T10:00:00Z");
        resource.put("updatedTime", "2026-12-22T10:00:00Z");
        resource.put("createdBy", "test");
        resource.put("updatedBy", "test");
        resource.put("version", 1);
        resource.set("labels", labels == null ? Json.mapper().createObjectNode() : labels);
        return resource;
    }

    private java.util.Optional<ObjectNode> find(String plan, String type, String id) {
        return store.stream()
                .filter(r -> r.get("plan").asString().equals(plan)
                        && r.get("type").asString().equals(type)
                        && r.get("id").asString().equals(id))
                .findFirst();
    }

    private static Map<String, String> selector(String query) {
        Map<String, String> out = new java.util.LinkedHashMap<>();
        if (query == null) {
            return out;
        }
        for (String param : query.split("&")) {
            String[] kv = param.split("=", 2);
            if (kv[0].equals("labelSelector")) {
                for (String term :
                        URLDecoder.decode(kv[1], StandardCharsets.UTF_8).split(",")) {
                    String[] pair = term.split("=", 2);
                    out.put(pair[0], pair[1]);
                }
            }
        }
        return out;
    }

    private static boolean matches(ObjectNode resource, Map<String, String> selector) {
        return selector.entrySet().stream()
                .allMatch(e -> e.getValue()
                        .equals(resource.get("labels").path(e.getKey()).asString()));
    }

    private record Result(int code, String stdout, String stderr) {}

    /** Runs the CLI with {@code plan} as the --plan of this invocation. */
    private Result cli(String plan, String... args) {
        List<String> all = new ArrayList<>(
                List.of("--server", "http://127.0.0.1:" + server.getAddress().getPort(), "--plan", plan));
        all.addAll(List.of(args));
        StringWriter out = new StringWriter();
        StringWriter err = new StringWriter();
        CommandLine cli = Main.newCommandLine();
        cli.setOut(new PrintWriter(out, true));
        cli.setErr(new PrintWriter(err, true));
        int code = cli.execute(all.toArray(String[]::new));
        return new Result(code, out.toString(), err.toString());
    }

    private void seed(String plan, String type, String id, String createdTime, String json) {
        ObjectNode resource =
                toResource(type, plan, id, (ObjectNode) Json.mapper().readTree(json));
        resource.put("createdTime", createdTime);
        store.add(resource);
    }

    private void seedPlanA() {
        seed(
                "a",
                "task",
                "2026-12-22:1",
                "2026-12-22T10:00:00Z",
                "{\"title\":\"one\",\"spec\":\"s1\",\"labels\":{\"k\":\"v\"}}");
        seed(
                "a",
                "task",
                "2026-12-22:2",
                "2026-12-22T10:01:00Z",
                "{\"title\":\"two\",\"spec\":\"s2\",\"blockedBy\":[\"2026-12-22:1\"]}");
        seed("a", "comment", "2026-12-22:3", "2026-12-22T10:02:00Z", "{\"task\":\"2026-12-22:1\",\"body\":\"hi\"}");
    }

    private List<ObjectNode> plan(String plan) {
        return store.stream().filter(r -> r.get("plan").asString().equals(plan)).toList();
    }

    private ObjectNode byOrigin(String plan, String sourceId) {
        return plan(plan).stream()
                .filter(r -> r.get("labels").path("origin-id").asString().equals(sourceId))
                .findFirst()
                .orElseThrow();
    }

    @Test
    void exportWritesOneLinePerResourceWithoutServerMetadata() {
        seedPlanA();

        Result result = cli("a", "export");

        assertThat(result.code()).isZero();
        List<String> lines = result.stdout().lines().toList();
        assertThat(lines).hasSize(3);
        JsonNode first = Json.mapper().readTree(lines.get(0));
        assertThat(first.get("type").asString()).isEqualTo("task");
        assertThat(first.get("id").asString()).isEqualTo("2026-12-22:1");
        assertThat(first.get("title").asString()).isEqualTo("one");
        assertThat(first.get("labels").get("k").asString()).isEqualTo("v");
        assertThat(first.has("version")).isFalse();
        assertThat(first.has("createdBy")).isFalse();
        JsonNode second = Json.mapper().readTree(lines.get(1));
        assertThat(second.get("blockedBy").get(0).asString()).isEqualTo("2026-12-22:1");
        // Comments follow the tasks they belong to.
        assertThat(Json.mapper().readTree(lines.get(2)).get("type").asString()).isEqualTo("comment");
    }

    @Test
    void exportWithSubplansReadsEachPlanOnItsOwnAndSkipsUnrelatedPlans() {
        seedPlanA();
        seed("a.sub", "task", "2026-12-22:4", "2026-12-22T11:00:00Z", "{\"title\":\"sub\",\"spec\":\"\"}");
        seed("b", "task", "2026-12-22:5", "2026-12-22T11:00:00Z", "{\"title\":\"other\",\"spec\":\"\"}");

        Result result = cli("a", "export", "--include-subplans", "--types", "task");

        assertThat(result.code()).isZero();
        assertThat(result.stdout()).contains("\"sub\"").doesNotContain("\"other\"");
        assertThat(result.stdout().lines().toList()).hasSize(3);
    }

    @Test
    void roundTripIntoAnotherPlanKeepsDagAndCommentsWithNewIds() throws IOException {
        seedPlanA();
        Path file = tmp.resolve("export.jsonl");
        Files.writeString(file, cli("a", "export").stdout());

        Result imported = cli("b", "import", "-f", file.toString());

        assertThat(imported.code()).isZero();
        JsonNode report = Json.mapper().readTree(imported.stdout());
        assertThat(report.get("created").asInt()).isEqualTo(3);
        assertThat(report.get("skipped").asInt()).isZero();
        assertThat(plan("b")).hasSize(3);

        ObjectNode one = byOrigin("b", "2026-12-22:1");
        ObjectNode two = byOrigin("b", "2026-12-22:2");
        ObjectNode comment = byOrigin("b", "2026-12-22:3");
        assertThat(one.get("id").asString()).isNotEqualTo("2026-12-22:1");
        assertThat(two.get("blockedBy").get(0).asString())
                .isEqualTo(one.get("id").asString());
        assertThat(comment.get("task").asString()).isEqualTo(one.get("id").asString());
        assertThat(comment.get("body").asString()).isEqualTo("hi");
        assertThat(one.get("labels").get("origin").asString()).isEqualTo("taskplan");
        assertThat(one.get("labels").get("k").asString()).isEqualTo("v");
    }

    @Test
    void reimportCreatesNothing() throws IOException {
        seedPlanA();
        Path file = tmp.resolve("export.jsonl");
        Files.writeString(file, cli("a", "export").stdout());
        cli("b", "import", "-f", file.toString());
        int before = plan("b").size();

        Result again = cli("b", "import", "-f", file.toString());

        assertThat(again.code()).isZero();
        JsonNode report = Json.mapper().readTree(again.stdout());
        assertThat(report.get("created").asInt()).isZero();
        assertThat(report.get("skipped").asInt()).isEqualTo(3);
        assertThat(plan("b")).hasSize(before);
    }

    @Test
    void forwardReferencesArePatchedAndUnknownTargetsDropped() throws IOException {
        Path file = tmp.resolve("forward.jsonl");
        Files.writeString(file, """
                {"type":"task","plan":"a","id":"2026-12-22:1","title":"A","spec":"","blockedBy":["2026-12-22:2"],"parent":"2026-12-22:99"}
                {"type":"task","plan":"a","id":"2026-12-22:2","title":"B","spec":""}
                """);

        Result result = cli("c", "import", "-f", file.toString());

        assertThat(result.code()).isZero();
        ObjectNode a = byOrigin("c", "2026-12-22:1");
        ObjectNode b = byOrigin("c", "2026-12-22:2");
        assertThat(a.get("blockedBy").get(0).asString()).isEqualTo(b.get("id").asString());
        assertThat(a.has("parent")).isFalse();
        JsonNode report = Json.mapper().readTree(result.stdout());
        assertThat(report.get("patched").asInt()).isEqualTo(1);
        assertThat(report.get("dropped").get(0).get("to").asString()).isEqualTo("2026-12-22:99");
        assertThat(requests)
                .anyMatch(r ->
                        r.startsWith("PATCH /api/v1/plans/c/task/" + a.get("id").asString()));
    }

    @Test
    void keepIdsIsRefusedForDayIdTypes() throws IOException {
        Path file = tmp.resolve("day.jsonl");
        Files.writeString(file, "{\"type\":\"task\",\"id\":\"2026-12-22:1\",\"title\":\"x\",\"spec\":\"\"}\n");

        Result result = cli("c", "import", "-f", file.toString(), "--keep-ids");

        assertThat(result.code()).isEqualTo(ExitCodes.INVALID_INPUT);
        assertThat(requests).isEmpty();
    }

    @Test
    void keepIdsKeepsNameIds() throws IOException {
        Path file = tmp.resolve("role.jsonl");
        Files.writeString(file, "{\"type\":\"role\",\"id\":\"admin\",\"rules\":[]}\n");

        Result result = cli("c", "import", "-f", file.toString(), "--keep-ids");

        assertThat(result.code()).isZero();
        assertThat(store)
                .anyMatch(r -> r.get("type").asString().equals("role")
                        && r.get("id").asString().equals("admin"));
    }

    @Test
    void malformedLineIsRejectedBeforeAnyWrite() throws IOException {
        Path file = tmp.resolve("bad.jsonl");
        Files.writeString(file, "{\"type\":\"task\",\"id\":\"2026-12-22:1\"}\nnot json\n");

        Result result = cli("c", "import", "-f", file.toString());

        assertThat(result.code()).isEqualTo(ExitCodes.INVALID_INPUT);
        assertThat(requests).isEmpty();
    }

    /** A bd export: an epic, a child started in bd with a parent, a blocker that is closed, and one comment. */
    private static final String BEADS_EXPORT = """
            {"_type":"issue","id":"proj-1","title":"Epic","description":"desc","status":"open","priority":1,"issue_type":"epic","labels":["area:mig","size=M"],"dependencies":[]}
            {"_type":"issue","id":"proj-2","title":"Child","description":"","design":"the design","status":"in_progress","priority":2,"issue_type":"task","assignee":"Arnaud","labels":["ready"],"dependencies":[{"issue_id":"proj-2","depends_on_id":"proj-1","type":"parent-child"},{"issue_id":"proj-2","depends_on_id":"proj-3","type":"blocks"}],"comments":[{"author":"alice","text":"hi","created_at":"2026-12-21T10:00:00Z"}]}
            {"_type":"issue","id":"proj-3","title":"Blocker","status":"closed","close_reason":"Fixed in abc","issue_type":"bug","dependencies":[{"issue_id":"proj-3","depends_on_id":"proj-1","type":"discovered-from"},{"issue_id":"proj-3","depends_on_id":"proj-9","type":"blocks"}]}
            """;

    @Test
    void beadsImportMapsIssuesDagAndCommentsAndIsIdempotent() throws IOException {
        Path file = tmp.resolve("issues.jsonl");
        Files.writeString(file, BEADS_EXPORT);

        Result result = cli("bd", "import", "beads", "-f", file.toString());

        assertThat(result.code()).isZero();
        JsonNode report = Json.mapper().readTree(result.stdout());
        assertThat(report.get("created").asInt()).isEqualTo(4);
        assertThat(report.get("skipped").asInt()).isZero();
        assertThat(plan("bd")).hasSize(4);

        ObjectNode epic = byOrigin("bd", "proj-1");
        ObjectNode child = byOrigin("bd", "proj-2");
        ObjectNode blocker = byOrigin("bd", "proj-3");
        assertThat(child.get("parent").asString()).isEqualTo(epic.get("id").asString());
        assertThat(child.get("blockedBy").get(0).asString())
                .isEqualTo(blocker.get("id").asString());
        assertThat(blocker.get("discoveredFrom").asString())
                .isEqualTo(epic.get("id").asString());
        assertThat(blocker.has("blockedBy")).isFalse();
        assertThat(epic.get("size").asString()).isEqualTo("M");
        assertThat(epic.get("labels").get("area").asString()).isEqualTo("mig");
        assertThat(epic.get("labels").get("origin").asString()).isEqualTo("beads");
        assertThat(child.get("status").asString()).isEqualTo("started");
        assertThat(child.get("labels").get("assignee").asString()).isEqualTo("Arnaud");
        assertThat(child.get("labels").get("src-ready").asString()).isEqualTo("true");
        assertThat(child.get("spec").asString()).contains("## Design").contains("the design");
        assertThat(blocker.get("status").asString()).isEqualTo("completed");
        assertThat(blocker.get("closeReason").asString()).isEqualTo("done");
        assertThat(blocker.get("outputSummary").asString()).isEqualTo("Fixed in abc");
        assertThat(blocker.get("outputFiles").isEmpty()).isTrue();
        assertThat(blocker.get("externalRef").get("key").asString()).isEqualTo("proj-3");

        ObjectNode comment = plan("bd").stream()
                .filter(r -> "comment".equals(r.get("type").asString()))
                .findFirst()
                .orElseThrow();
        assertThat(comment.get("task").asString()).isEqualTo(child.get("id").asString());
        assertThat(comment.get("body").asString()).startsWith("*Originally by alice, 2026-12-21T10:00:00Z*");
        assertThat(comment.get("labels").get("origin-id").asString()).isEqualTo("proj-2.comment-1");

        // The reference to proj-9, which is not in the file, is dropped and reported.
        assertThat(report.get("dropped").toString()).contains("proj-9");

        Result again = cli("bd", "import", "beads", "-f", file.toString());

        assertThat(again.code()).isZero();
        JsonNode rerun = Json.mapper().readTree(again.stdout());
        assertThat(rerun.get("created").asInt()).isZero();
        assertThat(rerun.get("skipped").asInt()).isEqualTo(4);
        assertThat(plan("bd")).hasSize(4);
    }

    @Test
    void beadsDryRunReportsAndWritesNothing() throws IOException {
        Path file = tmp.resolve("dry.jsonl");
        Files.writeString(file, BEADS_EXPORT);

        Result result = cli("bd", "import", "beads", "-f", file.toString(), "--dry-run");

        assertThat(result.code()).isZero();
        JsonNode report = Json.mapper().readTree(result.stdout());
        assertThat(report.get("dryRun").asBoolean()).isTrue();
        assertThat(report.get("tasks").asInt()).isEqualTo(3);
        assertThat(report.get("comments").asInt()).isEqualTo(1);
        assertThat(requests).isEmpty();
    }

    @Test
    void jiraImportsRecordedBundlesOnce() throws IOException {
        Path file = tmp.resolve("jira.jsonl");
        try (var in = getClass().getResourceAsStream("/jira/bundles-proj.jsonl")) {
            Files.write(file, in.readAllBytes());
        }

        Result dryRun = cli("jr", "import", "jira", "--input", file.toString(), "--dry-run");

        assertThat(dryRun.code()).isZero();
        assertThat(Json.mapper().readTree(dryRun.stdout()).get("tasks").asInt()).isEqualTo(7);
        assertThat(requests).isEmpty();

        Result first = cli("jr", "import", "jira", "--input", file.toString());

        assertThat(first.code()).isZero();
        assertThat(Json.mapper().readTree(first.stdout()).get("created").asInt())
                .isEqualTo(8);

        Result again = cli("jr", "import", "jira", "--input", file.toString());

        assertThat(again.code()).isZero();
        JsonNode rerun = Json.mapper().readTree(again.stdout());
        assertThat(rerun.get("created").asInt()).isZero();
        assertThat(rerun.get("skipped").asInt()).isEqualTo(8);
    }

    @Test
    void linearImportsRecordedBundlesOnce() throws IOException {
        Path file = tmp.resolve("linear.jsonl");
        try (var in = getClass().getResourceAsStream("/linear/bundles-team.jsonl")) {
            Files.write(file, in.readAllBytes());
        }

        Result dryRun = cli("ln", "import", "linear", "--input", file.toString(), "--dry-run");

        assertThat(dryRun.code()).isZero();
        assertThat(Json.mapper().readTree(dryRun.stdout()).get("tasks").asInt()).isEqualTo(5);
        assertThat(requests).isEmpty();

        Result first = cli("ln", "import", "linear", "--input", file.toString());

        assertThat(first.code()).isZero();
        assertThat(Json.mapper().readTree(first.stdout()).get("created").asInt())
                .isEqualTo(7);

        Result again = cli("ln", "import", "linear", "--input", file.toString());

        assertThat(again.code()).isZero();
        JsonNode rerun = Json.mapper().readTree(again.stdout());
        assertThat(rerun.get("created").asInt()).isZero();
        assertThat(rerun.get("skipped").asInt()).isEqualTo(7);
    }
}
