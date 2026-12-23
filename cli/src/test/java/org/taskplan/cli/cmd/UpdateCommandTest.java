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
import tools.jackson.databind.JsonNode;

/** {@code taskplan update} against a fake server: the calls made for each flag combination, and their exit codes. */
class UpdateCommandTest {

    /** One request as the fake server saw it. */
    record Seen(String method, String path, String body, Map<String, String> headers) {}

    /** A scripted response. */
    record Reply(int status, String body) {}

    private static final String ID = "2026-12-22:1";
    private static final String OTHER = "2026-12-22:2";
    private static final String TASK_PATH = "/api/v1/plans/p/task/" + ID;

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
        Seen request =
                new Seen(exchange.getRequestMethod(), exchange.getRequestURI().getPath(), body, headers);
        seen.add(request);
        Reply reply = router.apply(request);
        byte[] bytes = reply.body() == null ? new byte[0] : reply.body().getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        if (reply.status() == 204 || bytes.length == 0) {
            exchange.sendResponseHeaders(reply.status(), -1);
        } else {
            exchange.sendResponseHeaders(reply.status(), bytes.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(bytes);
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

    /** A task as the server returns it, with the given version and blockedBy list. */
    private static String task(long version, String... blockedBy) {
        StringBuilder list = new StringBuilder();
        for (String id : blockedBy) {
            list.append(list.isEmpty() ? "" : ",").append('"').append(id).append('"');
        }
        return "{\"id\":\"" + ID + "\",\"version\":" + version + ",\"blockedBy\":[" + list + "]}";
    }

    private static JsonNode json(String text) {
        return Json.mapper().readTree(text);
    }

    @Test
    void setAndLabelSendOneMergePatchWithTheGivenIfMatch() {
        router = request -> new Reply(200, task(6));

        int code = run(
                "update",
                ID,
                "--set",
                "status=completed",
                "--set",
                "priority=2",
                "--label",
                "ready=true",
                "--if-match",
                "5");

        assertThat(code).isZero();
        assertThat(seen).hasSize(1);
        Seen patch = seen.get(0);
        assertThat(patch.method()).isEqualTo("PATCH");
        assertThat(patch.path()).isEqualTo(TASK_PATH);
        assertThat(patch.headers()).containsEntry("content-type", "application/merge-patch+json");
        assertThat(patch.headers()).containsEntry("if-match", "\"5\"");
        JsonNode body = json(patch.body());
        assertThat(body.path("status").asString()).isEqualTo("completed");
        assertThat(body.path("priority").asInt()).isEqualTo(2);
        assertThat(body.path("labels").path("ready").asString()).isEqualTo("true");
        assertThat(out.toString()).contains("\"version\":6");
    }

    @Test
    void setValuesAreJsonWhenValidElseStringAndDottedFieldsNest() {
        router = request -> new Reply(200, task(1));

        run(
                "update",
                ID,
                "--set",
                "done=true",
                "--set",
                "title=2026 is great",
                "--set",
                "labels.a.b=x",
                "--set",
                "size=M");

        JsonNode body = json(seen.get(0).body());
        assertThat(body.path("done").isBoolean()).isTrue();
        assertThat(body.path("title").asString()).isEqualTo("2026 is great");
        assertThat(body.path("labels").path("a").path("b").asString()).isEqualTo("x");
        assertThat(body.path("size").asString()).isEqualTo("M");
    }

    @Test
    void patchWithoutIfMatchSendsNoConditionHeader() {
        run("update", ID, "--set", "status=started");

        assertThat(seen).hasSize(1);
        assertThat(seen.get(0).headers()).doesNotContainKey("if-match");
    }

    @Test
    void shortIdIsExpanded() {
        run("update", ":7", "--set", "status=started");

        assertThat(seen.get(0).path()).matches("/api/v1/plans/p/task/\\d{4}-\\d{2}-\\d{2}:7");
    }

    @Test
    void blockedByReadsTheTaskThenPatchesTheMergedListWithItsVersion() {
        router = request -> request.method().equals("GET")
                ? new Reply(200, task(9, OTHER))
                : new Reply(200, task(10, OTHER, "2026-12-22:3"));

        int code = run("update", ID, "--blocked-by", "2026-12-22:3");

        assertThat(code).isZero();
        assertThat(seen).hasSize(2);
        assertThat(seen.get(0).method()).isEqualTo("GET");
        assertThat(seen.get(0).path()).isEqualTo(TASK_PATH);
        Seen patch = seen.get(1);
        assertThat(patch.method()).isEqualTo("PATCH");
        assertThat(patch.headers()).containsEntry("if-match", "\"9\"");
        assertThat(json(patch.body()).path("blockedBy").size()).isEqualTo(2);
        assertThat(json(patch.body()).path("blockedBy").get(0).asString()).isEqualTo(OTHER);
        assertThat(json(patch.body()).path("blockedBy").get(1).asString()).isEqualTo("2026-12-22:3");
    }

    @Test
    void removeBlockedByDropsTheIdAndKeepsTheRest() {
        router = request -> request.method().equals("GET")
                ? new Reply(200, task(3, OTHER, "2026-12-22:3"))
                : new Reply(200, task(4, "2026-12-22:3"));

        int code = run("update", ID, "--remove-blocked-by", OTHER, "--if-match", "7");

        assertThat(code).isZero();
        Seen patch = seen.get(1);
        assertThat(patch.headers()).containsEntry("if-match", "\"7\"");
        assertThat(json(patch.body()).path("blockedBy").size()).isEqualTo(1);
        assertThat(json(patch.body()).path("blockedBy").get(0).asString()).isEqualTo("2026-12-22:3");
    }

    @Test
    void blockedByFailedReadStopsWithItsExitCode() {
        router = request -> new Reply(404, "{\"status\":404}");

        int code = run("update", ID, "--blocked-by", OTHER);

        assertThat(code).isEqualTo(ExitCodes.NOT_FOUND);
        assertThat(seen).hasSize(1);
    }

    private static final String VERSION_CONFLICT = "{\"status\":409,\"code\":\"version_conflict\"}";

    @Test
    void blockedByRereadsAndRecomputesAfterAVersionConflict() {
        router = request -> {
            boolean first = seen.size() <= 2;
            if (request.method().equals("GET")) {
                return new Reply(200, first ? task(9) : task(10, OTHER));
            }
            return first ? new Reply(409, VERSION_CONFLICT) : new Reply(200, task(11));
        };

        int code = run("update", ID, "--blocked-by", "2026-12-22:3");

        assertThat(code).isZero();
        assertThat(seen).extracting(Seen::method).containsExactly("GET", "PATCH", "GET", "PATCH");
        Seen retry = seen.get(3);
        assertThat(retry.headers()).containsEntry("if-match", "\"10\"");
        assertThat(json(retry.body()).path("blockedBy").size()).isEqualTo(2);
        assertThat(json(retry.body()).path("blockedBy").get(0).asString()).isEqualTo(OTHER);
        assertThat(out.toString()).contains("\"version\":11").doesNotContain("version_conflict");
    }

    @Test
    void blockedByRetriesAreBounded() {
        router = request -> request.method().equals("GET") ? new Reply(200, task(9)) : new Reply(409, VERSION_CONFLICT);

        int code = run("update", ID, "--blocked-by", OTHER, "--comment", "note");

        assertThat(code).isEqualTo(ExitCodes.CONFLICT);
        assertThat(seen).hasSize(2 * UpdateCommand.MAX_UPDATE_ATTEMPTS);
        assertThat(seen).extracting(Seen::method).doesNotContain("POST");
    }

    @Test
    void blockedByVersionConflictWithTheGivenIfMatchIsNotRetried() {
        router = request -> request.method().equals("GET") ? new Reply(200, task(9)) : new Reply(409, VERSION_CONFLICT);

        int code = run("update", ID, "--blocked-by", OTHER, "--if-match", "7");

        assertThat(code).isEqualTo(ExitCodes.CONFLICT);
        assertThat(seen).extracting(Seen::method).containsExactly("GET", "PATCH");
    }

    @Test
    void commentOnlyPostsACommentAndPrintsIt() {
        router = request -> new Reply(201, "{\"id\":\"c1\",\"kind\":\"comment\"}");

        int code = run("update", ID, "--comment", "looks good");

        assertThat(code).isZero();
        assertThat(seen).hasSize(1);
        Seen post = seen.get(0);
        assertThat(post.method()).isEqualTo("POST");
        assertThat(post.path()).isEqualTo("/api/v1/plans/p/comment");
        JsonNode body = json(post.body());
        assertThat(body.path("task").asString()).isEqualTo(ID);
        assertThat(body.path("kind").asString()).isEqualTo("comment");
        assertThat(body.path("body").asString()).isEqualTo("looks good");
        assertThat(out.toString()).isEqualTo("{\"id\":\"c1\",\"kind\":\"comment\"}\n");
    }

    @Test
    void contextFromFilePostsAContextComment() {
        Path file = tmp.resolve("ctx.md");
        try {
            Files.writeString(file, "some context");
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
        router = request -> new Reply(201, "{\"id\":\"c2\",\"kind\":\"context\"}");

        int code = run("update", ID, "--context", file.toString());

        assertThat(code).isZero();
        JsonNode body = json(seen.get(0).body());
        assertThat(body.path("kind").asString()).isEqualTo("context");
        assertThat(body.path("body").asString()).isEqualTo("some context");
    }

    @Test
    void fieldChangesAndCommentPatchFirstThenCommentAndPrintTheTask() {
        router = request ->
                request.method().equals("PATCH") ? new Reply(200, task(8)) : new Reply(201, "{\"id\":\"c3\"}");

        int code = run("update", ID, "--set", "status=completed", "--comment", "done");

        assertThat(code).isZero();
        assertThat(seen).extracting(Seen::method).containsExactly("PATCH", "POST");
        assertThat(out.toString()).contains("\"version\":8").doesNotContain("\"c3\"");
    }

    @Test
    void conflictFromTheHolderCheckIsExitCodeThreeAndNoCommentIsPosted() {
        router = request -> request.method().equals("PATCH")
                ? new Reply(409, "{\"status\":409,\"code\":\"conflict\"}")
                : new Reply(201, "{}");

        int code = run("update", ID, "--set", "status=started", "--comment", "note");

        assertThat(code).isEqualTo(ExitCodes.CONFLICT);
        assertThat(seen).extracting(Seen::method).containsExactly("PATCH");
    }

    @Test
    void commentFailureIsReportedAfterThePatchSucceeded() {
        router = request ->
                request.method().equals("PATCH") ? new Reply(200, task(2)) : new Reply(400, "{\"status\":400}");

        int code = run("update", ID, "--set", "status=started", "--comment", "note");

        assertThat(code).isEqualTo(ExitCodes.INVALID_INPUT);
        assertThat(seen).hasSize(2);
    }

    @Test
    void noChangeIsAUsageErrorWithoutAnyCall() {
        int code = run("update", ID);

        assertThat(code).isEqualTo(ExitCodes.INVALID_INPUT);
        assertThat(seen).isEmpty();
    }

    @Test
    void commentAndContextTogetherAreRejectedWithoutAnyCall() {
        int code = run("update", ID, "--comment", "a", "--context", "b");

        assertThat(code).isEqualTo(ExitCodes.INVALID_INPUT);
        assertThat(seen).isEmpty();
    }

    @Test
    void setWithoutEqualsIsRejectedWithoutAnyCall() {
        int code = run("update", ID, "--set", "status");

        assertThat(code).isEqualTo(ExitCodes.INVALID_INPUT);
        assertThat(seen).isEmpty();
    }

    @Test
    void setBlockedByConflictsWithTheBlockedByFlags() {
        int code = run("update", ID, "--set", "blockedBy=[]", "--blocked-by", OTHER);

        assertThat(code).isEqualTo(ExitCodes.INVALID_INPUT);
        assertThat(seen).isEmpty();
    }

    @Test
    void commandIsRegisteredOnTheRootCommand() {
        CommandLine cli = Main.newCommandLine();

        assertThat(cli.getSubcommands().keySet()).contains("update");
    }
}
