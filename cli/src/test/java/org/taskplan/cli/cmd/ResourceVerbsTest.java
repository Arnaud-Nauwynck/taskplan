package org.taskplan.cli.cmd;

import static org.assertj.core.api.Assertions.assertThat;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Function;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.taskplan.cli.Main;
import org.taskplan.cli.client.ExitCodes;
import org.taskplan.client.Json;
import picocli.CommandLine;
import tools.jackson.core.type.TypeReference;

/** The generic verbs against a fake server: method, path, query, headers and body of each request, and watch resume. */
class ResourceVerbsTest {

    /** One request as the fake server saw it. */
    record Seen(String method, String path, String query, String body, Map<String, String> headers) {}

    /** A scripted response; a status of 204 has no body. */
    record Reply(int status, String body) {}

    private HttpServer server;
    private final List<Seen> seen = new CopyOnWriteArrayList<>();
    private Function<Seen, Reply> router = request -> new Reply(200, "{}");

    private final StringWriter out = new StringWriter();
    private final StringWriter err = new StringWriter();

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
        Map<String, String> headers = new TreeMap<>();
        exchange.getRequestHeaders().forEach((k, v) -> headers.put(k.toLowerCase(Locale.ROOT), v.get(0)));
        Seen request = new Seen(
                exchange.getRequestMethod(),
                exchange.getRequestURI().getPath(),
                exchange.getRequestURI().getRawQuery(),
                body,
                headers);
        seen.add(request);
        Reply reply = router.apply(request);
        if (reply.status() < 0) {
            // Simulated network failure: the connection closes before any response.
            exchange.close();
            return;
        }
        byte[] bytes = reply.body() == null ? new byte[0] : reply.body().getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        if (reply.status() == 204 || bytes.length == 0) {
            exchange.sendResponseHeaders(reply.status(), -1);
        } else {
            exchange.sendResponseHeaders(reply.status(), bytes.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(bytes);
            }
        }
        exchange.close();
    }

    private int run(String... args) {
        String[] prefix = {"--server", "http://127.0.0.1:" + server.getAddress().getPort(), "--plan", "p"};
        String[] all = new String[prefix.length + args.length];
        System.arraycopy(prefix, 0, all, 0, prefix.length);
        System.arraycopy(args, 0, all, prefix.length, args.length);
        CommandLine cli = Main.newCommandLine();
        cli.setOut(new PrintWriter(out, true));
        cli.setErr(new PrintWriter(err, true));
        return cli.execute(all);
    }

    private static final String ID = "2026-12-22:1";

    @Test
    void getUsesPlanTypeAndIdPath() {
        router = request -> new Reply(200, "{\"id\":\"" + ID + "\"}");

        int code = run("get", "task", ID);

        assertThat(code).isZero();
        Seen request = seen.get(0);
        assertThat(request.method()).isEqualTo("GET");
        assertThat(request.path()).isEqualTo("/api/v1/plans/p/task/" + ID);
        assertThat(request.body()).isEmpty();
        assertThat(request.headers()).containsEntry("accept", "application/json");
        assertThat(out.toString()).isEqualTo("{\"id\":\"" + ID + "\"}\n");
    }

    @Test
    void planPathSegmentsAreEncoded() {
        int code = run("get", "role", "admin team");

        assertThat(code).isZero();
        // The fake server decodes the path, so the id arrives as typed; the request line carries %20.
        assertThat(seen.get(0).path()).isEqualTo("/api/v1/plans/p/role/admin team");
    }

    @Test
    void shortTaskIdIsExpandedAndDayIdsStayCanonical() {
        run("get", "task", ":7");
        assertThat(seen.get(0).path()).matches("/api/v1/plans/p/task/\\d{4}-\\d{2}-\\d{2}:7");

        run("get", "task", ID);
        assertThat(seen.get(1).path()).isEqualTo("/api/v1/plans/p/task/" + ID);
    }

    @Test
    void invalidShortIdIsExitCodeFiveWithoutCallingTheServer() {
        int code = run("get", "task", "not-an-id");

        assertThat(code).isEqualTo(ExitCodes.INVALID_INPUT);
        assertThat(seen).isEmpty();
        assertThat(out.toString()).contains("invalid-id");
    }

    @Test
    void missingPlanIsAUsageError() {
        CommandLine cli = Main.newCommandLine();
        cli.setOut(new PrintWriter(out, true));
        cli.setErr(new PrintWriter(err, true));

        int code = cli.execute("--server", "http://127.0.0.1:1", "get", "task", ID);

        assertThat(code).isEqualTo(2);
        assertThat(err.toString()).contains("No plan");
        assertThat(out.toString()).isEmpty();
    }

    @Test
    void listSendsSelectorsLimitAndSort() {
        router = request -> new Reply(200, "{\"items\":[],\"version\":3,\"continue\":null}");

        int code = run(
                "list",
                "task",
                "-l",
                "ready=true",
                "--field-selector",
                "status=unstarted",
                "--sort",
                "-createdTime",
                "--limit",
                "5");

        assertThat(code).isZero();
        Seen request = seen.get(0);
        assertThat(request.method()).isEqualTo("GET");
        assertThat(request.path()).isEqualTo("/api/v1/plans/p/task");
        assertThat(request.query())
                .isEqualTo("labelSelector=ready%3Dtrue&fieldSelector=status%3Dunstarted&sort=-createdTime&limit=5");
        assertThat(out.toString()).isEqualTo("{\"items\":[],\"version\":3,\"continue\":null}\n");
    }

    @Test
    void listWithViewRunsTheStoredQueryOfTheViewAgainstItsTargetType() {
        router = request -> request.path().endsWith("/view/ready-tasks")
                ? new Reply(
                        200,
                        "{\"targetType\":\"task\",\"labelSelector\":\"ready=true\","
                                + "\"fieldSelector\":\"status in (unstarted,started)\",\"sort\":\"priority\",\"q\":\"auth\"}")
                : new Reply(200, "{\"items\":[],\"version\":1,\"continue\":null}");

        int code = run("list", "--view", "ready-tasks");

        assertThat(code).isZero();
        assertThat(seen).hasSize(2);
        assertThat(seen.get(0).method()).isEqualTo("GET");
        assertThat(seen.get(0).path()).isEqualTo("/api/v1/plans/p/view/ready-tasks");
        Seen list = seen.get(1);
        assertThat(list.path()).isEqualTo("/api/v1/plans/p/task");
        assertThat(list.query())
                .isEqualTo("labelSelector=ready%3Dtrue&fieldSelector=status%20in%20%28unstarted%2Cstarted%29"
                        + "&sort=priority&q=auth");
    }

    @Test
    void listWithViewLetsExplicitFlagsReplaceTheStoredQuery() {
        router = request -> request.path().endsWith("/view/ready-tasks")
                ? new Reply(200, "{\"targetType\":\"task\",\"labelSelector\":\"ready=true\",\"sort\":\"priority\"}")
                : new Reply(200, "{\"items\":[],\"version\":1,\"continue\":null}");

        int code = run("list", "task", "--view", "ready-tasks", "-l", "area=api", "--sort", "-createdTime");

        assertThat(code).isZero();
        assertThat(seen.get(1).query()).isEqualTo("labelSelector=area%3Dapi&sort=-createdTime");
    }

    @Test
    void listWithViewOfAnotherTypeIsAUsageError() {
        router = request -> new Reply(200, "{\"targetType\":\"task\"}");

        int code = run("list", "comment", "--view", "ready-tasks");

        assertThat(code).isNotZero();
        assertThat(seen).hasSize(1);
    }

    @Test
    void listWithoutTypeOrViewIsAUsageError() {
        int code = run("list");

        assertThat(code).isNotZero();
        assertThat(seen).isEmpty();
    }

    @Test
    void listAllPagesFollowsContinueAndPrintsOneDocument() {
        router = request -> request.query() != null && request.query().contains("continue=c1")
                ? new Reply(200, "{\"items\":[{\"id\":\"b\"}],\"version\":9,\"continue\":null}")
                : new Reply(200, "{\"items\":[{\"id\":\"a\"}],\"version\":8,\"continue\":\"c1\"}");

        int code = run("list", "task", "--all-pages");

        assertThat(code).isZero();
        assertThat(seen).hasSize(2);
        assertThat(seen.get(1).query()).isEqualTo("continue=c1");
        Map<String, Object> doc = Json.mapper().readValue(out.toString(), new TypeReference<>() {});
        assertThat(doc).containsEntry("version", 8).containsEntry("continue", null);
        assertThat((List<?>) doc.get("items")).hasSize(2);
    }

    @Test
    void createPostsTheFileBody() throws IOException {
        Path file = Files.writeString(tmp.resolve("task.json"), "{\"title\":\"x\"}");
        router = request -> new Reply(201, "{\"id\":\"" + ID + "\"}");

        int code = run("create", "task", "-f", file.toString());

        assertThat(code).isZero();
        Seen request = seen.get(0);
        assertThat(request.method()).isEqualTo("POST");
        assertThat(request.path()).isEqualTo("/api/v1/plans/p/task");
        assertThat(request.body()).isEqualTo("{\"title\":\"x\"}");
        assertThat(request.headers()).containsEntry("content-type", "application/json");
    }

    @Test
    void createReadsStdinWithDash() {
        // Stdin is replaced for the duration of the call; the body is what the server must see.
        java.io.InputStream original = System.in;
        System.setIn(new java.io.ByteArrayInputStream("{\"title\":\"from-stdin\"}".getBytes(StandardCharsets.UTF_8)));
        try {
            int code = run("create", "task", "-f", "-");

            assertThat(code).isZero();
            assertThat(seen.get(0).body()).isEqualTo("{\"title\":\"from-stdin\"}");
        } finally {
            System.setIn(original);
        }
    }

    /** A status that makes the fake server drop the connection without a response. */
    private static final int DROP = -1;

    @Test
    void taskFlagsBuildTheTaskBody() throws IOException {
        router = request -> new Reply(201, "{\"id\":\"" + ID + "\"}");

        int code = run(
                "create",
                "--title",
                "Fix login",
                "--spec",
                "the spec",
                "--type",
                "bug",
                "--priority",
                "1",
                "--parent",
                ":3",
                "--blocked-by",
                ID,
                "--blocked-by",
                "2026-12-21:2",
                "--discovered-from",
                ID,
                "--label",
                "area=api",
                "--label",
                "ready=true",
                "--preprompt",
                "be brief",
                "--context-command",
                "git log -1",
                "--shell-command",
                "make test",
                "--status",
                "unstarted",
                "--size",
                "S",
                "--estimate",
                "PT2H");

        assertThat(code).isZero();
        Seen request = seen.get(0);
        assertThat(request.method()).isEqualTo("POST");
        assertThat(request.path()).isEqualTo("/api/v1/plans/p/task");
        Map<String, Object> sent = Json.mapper().readValue(request.body(), new TypeReference<>() {});
        assertThat(sent)
                .containsEntry("title", "Fix login")
                .containsEntry("spec", "the spec")
                .containsEntry("kind", "bug")
                .containsEntry("priority", 1)
                .containsEntry("discoveredFrom", ID)
                .containsEntry("labels", Map.of("area", "api", "ready", "true"))
                .containsEntry("preprompt", "be brief")
                .containsEntry("contextCommands", List.of("git log -1"))
                .containsEntry("shellCommand", "make test")
                .containsEntry("status", "unstarted")
                .containsEntry("size", "S")
                .containsEntry("estimatedDuration", "PT2H");
        assertThat(sent.get("parent")).asString().matches("\\d{4}-\\d{2}-\\d{2}:3");
        assertThat(sent.get("blockedBy")).isEqualTo(List.of(ID, "2026-12-21:2"));
        assertThat(request.headers()).containsKey("idempotency-key");
    }

    @Test
    void taskTypeArgumentIsOptionalAndSpecFromStdinIsOnlyTheSpec() {
        java.io.InputStream original = System.in;
        System.setIn(new java.io.ByteArrayInputStream("from stdin".getBytes(StandardCharsets.UTF_8)));
        try {
            router = request -> new Reply(201, "{}");

            int code = run("create", "task", "--title", "t", "--desc", "-");

            assertThat(code).isZero();
            assertThat(seen.get(0).body()).contains("\"spec\":\"from stdin\"");
        } finally {
            System.setIn(original);
        }
    }

    @Test
    void retryAfterNetworkErrorReusesTheIdempotencyKey() {
        int[] calls = {0};
        router = request -> ++calls[0] == 1 ? new Reply(DROP, null) : new Reply(201, "{\"id\":\"" + ID + "\"}");

        int code = run("create", "--title", "t");

        assertThat(code).isZero();
        assertThat(seen).hasSize(2);
        String first = seen.get(0).headers().get("idempotency-key");
        assertThat(first).isNotBlank();
        assertThat(seen.get(1).headers()).containsEntry("idempotency-key", first);
        assertThat(seen.get(1).body()).isEqualTo(seen.get(0).body());
    }

    @Test
    void noRetryWhenTheServerAnswers() {
        router = request -> new Reply(422, "{\"code\":\"idempotency_mismatch\"}");

        int code = run("create", "--title", "t");

        assertThat(seen).hasSize(1);
        assertThat(code).isNotZero();
    }

    @Test
    void badLabelIsRejectedBeforeAnyRequest() {
        int code = run("create", "--title", "t", "--label", "nokey");

        assertThat(code).isNotZero();
        assertThat(seen).isEmpty();
        assertThat(out.toString()).contains("invalid-input");
    }

    @Test
    void taskFlagsNeedATitle() {
        int code = run("create", "--spec", "x");

        assertThat(code).isNotZero();
        assertThat(seen).isEmpty();
    }

    @Test
    void applyReplacesWithTheCurrentVersionWhenBodyHasNone() throws IOException {
        Path file = Files.writeString(tmp.resolve("t.json"), "{\"title\":\"new\"}");
        router = request -> request.method().equals("GET")
                ? new Reply(200, "{\"id\":\"" + ID + "\",\"version\":4}")
                : new Reply(200, "{}");

        int code = run("apply", "task", ID, "-f", file.toString());

        assertThat(code).isZero();
        assertThat(seen).hasSize(2);
        assertThat(seen.get(0).method()).isEqualTo("GET");
        Seen put = seen.get(1);
        assertThat(put.method()).isEqualTo("PUT");
        assertThat(put.path()).isEqualTo("/api/v1/plans/p/task/" + ID);
        Map<String, Object> sent = Json.mapper().readValue(put.body(), new TypeReference<>() {});
        assertThat(sent).containsEntry("title", "new").containsEntry("version", 4);
    }

    @Test
    void applyKeepsTheBodysOwnVersion() throws IOException {
        Path file = Files.writeString(tmp.resolve("t.json"), "{\"title\":\"new\",\"version\":2}");
        router = request -> request.method().equals("GET") ? new Reply(200, "{\"version\":4}") : new Reply(200, "{}");

        run("apply", "task", ID, "-f", file.toString());

        Map<String, Object> sent = Json.mapper().readValue(seen.get(1).body(), new TypeReference<>() {});
        assertThat(sent).containsEntry("version", 2);
    }

    @Test
    void applyCreatesWhenTheResourceIsMissing() throws IOException {
        Path file = Files.writeString(tmp.resolve("t.json"), "{\"title\":\"new\",\"version\":1}");
        router = request -> request.method().equals("GET") ? new Reply(404, "{\"status\":404}") : new Reply(201, "{}");

        int code = run("apply", "task", ID, "-f", file.toString());

        assertThat(code).isZero();
        assertThat(seen.get(1).method()).isEqualTo("POST");
        assertThat(seen.get(1).path()).isEqualTo("/api/v1/plans/p/task");
        assertThat(seen.get(1).body()).doesNotContain("version");
    }

    @Test
    void patchSendsMergePatchWithIfMatch() {
        router = request -> new Reply(200, "{\"version\":5}");

        int code = run("patch", "task", ID, "-p", "{\"status\":\"completed\"}", "--if-match", "4");

        assertThat(code).isZero();
        Seen request = seen.get(0);
        assertThat(request.method()).isEqualTo("PATCH");
        assertThat(request.path()).isEqualTo("/api/v1/plans/p/task/" + ID);
        assertThat(request.body()).isEqualTo("{\"status\":\"completed\"}");
        assertThat(request.headers()).containsEntry("content-type", "application/merge-patch+json");
        assertThat(request.headers()).containsEntry("if-match", "\"4\"");
    }

    @Test
    void patchWithoutIfMatchSendsNoConditionHeader() {
        run("patch", "task", ID, "-p", "{}");

        assertThat(seen.get(0).headers()).doesNotContainKey("if-match");
    }

    @Test
    void patchNeedsExactlyOneSource() {
        int code = run("patch", "task", ID);

        assertThat(code).isEqualTo(ExitCodes.INVALID_INPUT);
        assertThat(seen).isEmpty();
    }

    @Test
    void deleteSendsDeleteAndPrintsNothingOnNoContent() {
        router = request -> new Reply(204, null);

        int code = run("delete", "task", ID);

        assertThat(code).isZero();
        assertThat(seen.get(0).method()).isEqualTo("DELETE");
        assertThat(seen.get(0).path()).isEqualTo("/api/v1/plans/p/task/" + ID);
        assertThat(out.toString()).isEmpty();
        assertThat(seen.get(0).query()).isNull();
    }

    @Test
    void deleteSendsPropagationAndPrintsTheAcceptedResource() {
        String deleting = "{\"id\":\"" + ID + "\",\"deletionTime\":\"2026-12-22T10:00:00Z\"}";
        router = request -> new Reply(202, deleting);

        int code = run("delete", "task", ID, "--propagation", "orphan");

        assertThat(code).isZero();
        assertThat(seen.get(0).query()).isEqualTo("propagation=orphan");
        assertThat(out.toString().strip()).isEqualTo(deleting);
    }

    @Test
    void deleteWithForceSendsForceTrue() {
        router = request -> new Reply(204, null);

        int code = run("delete", "workspace", "w1", "--force");

        assertThat(code).isZero();
        assertThat(seen.get(0).path()).isEqualTo("/api/v1/plans/p/workspace/w1");
        assertThat(seen.get(0).query()).isEqualTo("force=true");
        assertThat(out.toString()).isEmpty();
    }

    @Test
    void deleteCombinesForceWithPropagation() {
        router = request -> new Reply(204, null);

        int code = run("delete", "workspace", "w1", "--propagation", "orphan", "--force");

        assertThat(code).isZero();
        assertThat(seen.get(0).query()).isEqualTo("propagation=orphan&force=true");
    }

    @Test
    void notFoundMapsToExitCodeFour() {
        router = request -> new Reply(404, "{\"status\":404,\"code\":\"not-found\"}");

        int code = run("get", "task", ID);

        assertThat(code).isEqualTo(ExitCodes.NOT_FOUND);
        assertThat(out.toString()).contains("not-found");
    }

    @Test
    void watchStreamsLinesAndResumesAfterDroppedConnection() {
        router = request -> request.query().contains("sinceVersion=6") ? new Reply(200, """
                        {"event":"BOOKMARK","version":6}
                        {"event":"ADDED","version":7,"object":{"id":"c"}}
                        {"event":"ERROR","error":{"code":"forbidden","status":403,"title":"Forbidden","detail":"no"}}
                        """) : new Reply(200, """
                        {"event":"BOOKMARK","version":5}
                        {"event":"ADDED","version":6,"object":{"id":"b"}}
                        """);

        int code = run("watch", "task");

        assertThat(code).isEqualTo(ExitCodes.AUTH);
        assertThat(seen).hasSize(2);
        assertThat(seen.get(0).path()).isEqualTo("/api/v1/plans/p/task");
        assertThat(seen.get(0).query()).contains("watch=true").doesNotContain("sinceVersion");
        assertThat(seen.get(0).headers()).containsEntry("accept", "application/x-ndjson");
        assertThat(seen.get(1).query()).contains("watch=true").contains("sinceVersion=6");
        assertThat(out.toString().lines().toList())
                .containsExactly(
                        "{\"event\":\"BOOKMARK\",\"version\":5}",
                        "{\"event\":\"ADDED\",\"version\":6,\"object\":{\"id\":\"b\"}}",
                        "{\"event\":\"BOOKMARK\",\"version\":6}",
                        "{\"event\":\"ADDED\",\"version\":7,\"object\":{\"id\":\"c\"}}",
                        "{\"event\":\"ERROR\",\"error\":{\"code\":\"forbidden\",\"status\":403,\"title\":\"Forbidden\",\"detail\":\"no\"}}");
    }

    @Test
    void watchResumesFromSinceVersionAndFiltersByIdAndSelector() {
        router = request -> new Reply(200, "{\"event\":\"ERROR\",\"error\":{\"status\":403}}\n");

        run("watch", "task", ID, "-l", "ready=true", "--since-version", "3");

        String query = seen.get(0).query();
        assertThat(query).contains("sinceVersion=3").contains("labelSelector=ready%3Dtrue");
        assertThat(query).contains("fieldSelector=id%3D2026-12-22%3A1");
    }

    @Test
    void watchExitsOn410WithoutRelist() {
        router = request -> new Reply(410, "{\"status\":410,\"code\":\"gone\"}");

        int code = run("watch", "task", "--since-version", "1");

        assertThat(code).isEqualTo(ExitCodes.INVALID_INPUT);
        assertThat(seen).hasSize(1);
        assertThat(out.toString()).contains("gone");
    }

    @Test
    void watchRelistsOn410AndResumesFromTheListVersion() {
        router = request -> {
            String query = request.query() == null ? "" : request.query();
            if (query.contains("watch=true")) {
                return query.contains("sinceVersion=9")
                        ? new Reply(200, "{\"event\":\"ERROR\",\"error\":{\"status\":403}}\n")
                        : new Reply(410, "{\"status\":410,\"code\":\"gone\"}");
            }
            return new Reply(200, "{\"items\":[{\"id\":\"a\"}],\"version\":9,\"continue\":null}");
        };

        int code = run("watch", "task", "--since-version", "1", "--relist");

        assertThat(code).isEqualTo(ExitCodes.AUTH);
        assertThat(seen).hasSize(3);
        assertThat(seen.get(1).method()).isEqualTo("GET");
        assertThat(seen.get(1).query()).isNull();
        assertThat(out.toString().lines().toList())
                .containsExactly(
                        "{\"event\":\"ADDED\",\"version\":9,\"object\":{\"id\":\"a\"}}",
                        "{\"event\":\"ERROR\",\"error\":{\"status\":403}}");
    }

    @Test
    void verbsAreRegisteredOnTheRootCommand() {
        CommandLine cli = Main.newCommandLine();

        assertThat(cli.getSubcommands().keySet())
                .contains("get", "list", "create", "apply", "patch", "delete", "watch");
    }
}
