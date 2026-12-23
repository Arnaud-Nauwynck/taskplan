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
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Function;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.taskplan.cli.Main;
import org.taskplan.client.Json;
import picocli.CommandLine;
import tools.jackson.databind.JsonNode;

/** {@code taskplan close} against a fake server: the request bodies per reason, the lease release and newlyUnblocked. */
class CloseCommandTest {

    /** One request as the fake server saw it. */
    record Seen(String method, String path, String query, String body, Map<String, String> headers) {}

    /** A scripted response. */
    record Reply(int status, String body) {}

    private static final String ID = "2026-12-22:1";
    private static final String OTHER = "2026-12-22:2";
    private static final String TASK_PATH = "/api/v1/plans/p/task/" + ID;
    private static final String TASKS_PATH = "/api/v1/plans/p/task";
    private static final String LEASE_PATH = "/api/v1/plans/p/lease/" + ID;

    private HttpServer server;
    private final List<Seen> seen = new CopyOnWriteArrayList<>();
    private Function<Seen, Reply> router = request -> new Reply(200, "{}");

    private final StringWriter out = new StringWriter();
    private final StringWriter err = new StringWriter();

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
        String query = exchange.getRequestURI().getRawQuery();
        Seen request =
                new Seen(exchange.getRequestMethod(), exchange.getRequestURI().getPath(), query, body, headers);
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

    /** The default router: the PATCH echoes a closed task, the lease DELETE succeeds, and no task is blocked by it. */
    private static Reply defaultReply(Seen request) {
        if (request.method().equals("PATCH")) {
            return new Reply(200, "{\"id\":\"" + ID + "\",\"version\":4,\"status\":\"completed\"}");
        }
        if (request.method().equals("DELETE")) {
            return new Reply(204, null);
        }
        return new Reply(200, "{\"items\":[],\"version\":1}");
    }

    private static JsonNode json(String text) {
        return Json.mapper().readTree(text);
    }

    private Seen only(String method) {
        return seen.stream().filter(s -> s.method().equals(method)).findFirst().orElseThrow();
    }

    @Test
    void doneSendsCompletedWithSummaryAndFilesAndReleasesTheLease() {
        router = CloseCommandTest::defaultReply;

        int code = run("close", ID, "--reason", "done", "--summary", "All good", "--files", "b.txt", "a.txt");

        assertThat(code).isZero();
        Seen patch = only("PATCH");
        assertThat(patch.path()).isEqualTo(TASK_PATH);
        assertThat(patch.headers()).containsEntry("content-type", "application/merge-patch+json");
        JsonNode body = json(patch.body());
        assertThat(body.path("status").asString()).isEqualTo("completed");
        assertThat(body.path("closeReason").asString()).isEqualTo("done");
        assertThat(body.path("outputSummary").asString()).isEqualTo("All good");
        assertThat(body.path("outputFiles").size()).isEqualTo(2);
        assertThat(body.path("outputFiles").get(0).asString()).isEqualTo("a.txt");
        assertThat(body.path("outputFiles").get(1).asString()).isEqualTo("b.txt");
        assertThat(body.has("duplicateOf")).isFalse();
        assertThat(only("DELETE").path()).isEqualTo(LEASE_PATH);
        assertThat(json(out.toString()).path("task").path("status").asString()).isEqualTo("completed");
        assertThat(json(out.toString()).path("newlyUnblocked").size()).isZero();
    }

    @Test
    void wontdoAndDuplicateSendCanceledAndDuplicateNeedsDuplicateOf() {
        router = CloseCommandTest::defaultReply;

        assertThat(run("close", ID, "--reason", "wontdo", "--summary", "no", "--files", "x"))
                .isZero();
        assertThat(json(only("PATCH").body()).path("status").asString()).isEqualTo("canceled");
        assertThat(json(only("PATCH").body()).path("closeReason").asString()).isEqualTo("wontdo");

        seen.clear();
        assertThat(run("close", ID, "--reason", "duplicate", "--summary", "dup", "--files", "x"))
                .isNotZero();
        assertThat(seen).isEmpty();

        seen.clear();
        assertThat(run(
                        "close",
                        ID,
                        "--reason",
                        "duplicate",
                        "--summary",
                        "dup",
                        "--files",
                        "x",
                        "--duplicate-of",
                        ":7"))
                .isZero();
        JsonNode body = json(only("PATCH").body());
        assertThat(body.path("status").asString()).isEqualTo("canceled");
        assertThat(body.path("closeReason").asString()).isEqualTo("duplicate");
        assertThat(body.path("duplicateOf").asString()).matches("\\d{4}-\\d{2}-\\d{2}:7");
    }

    @Test
    void canceledFlagOverridesDoneStatus() {
        router = CloseCommandTest::defaultReply;

        run("close", ID, "--reason", "done", "--summary", "s", "--files", "x", "--canceled");

        JsonNode body = json(only("PATCH").body());
        assertThat(body.path("status").asString()).isEqualTo("canceled");
        assertThat(body.path("closeReason").asString()).isEqualTo("done");
    }

    @Test
    void missingReasonSummaryOrFilesIsRejectedWithoutCalling() {
        assertThat(run("close", ID, "--summary", "s", "--files", "x")).isNotZero();
        assertThat(run("close", ID, "--reason", "done", "--files", "x")).isNotZero();
        assertThat(run("close", ID, "--reason", "done", "--summary", "s")).isNotZero();
        assertThat(run("close", ID, "--reason", "done", "--summary", "s", "--files", "x", "--files-from-git"))
                .isNotZero();
        assertThat(seen).isEmpty();
    }

    @Test
    void commentIsPostedAfterThePatch() {
        router = CloseCommandTest::defaultReply;

        run("close", ID, "--reason", "done", "--summary", "s", "--files", "x", "--comment", "bye");

        assertThat(seen.get(0).method()).isEqualTo("PATCH");
        Seen comment = seen.get(1);
        assertThat(comment.method()).isEqualTo("POST");
        assertThat(comment.path()).isEqualTo("/api/v1/plans/p/comment");
        assertThat(json(comment.body()).path("kind").asString()).isEqualTo("comment");
        assertThat(json(comment.body()).path("body").asString()).isEqualTo("bye");
        assertThat(json(comment.body()).path("task").asString()).isEqualTo(ID);
    }

    @Test
    void missingLeaseIsNotAnError() {
        router = request -> request.method().equals("DELETE")
                ? new Reply(404, "{\"status\":404,\"code\":\"not-found\"}")
                : defaultReply(request);

        int code = run("close", ID, "--reason", "done", "--summary", "s", "--files", "x");

        assertThat(code).isZero();
    }

    @Test
    void newlyUnblockedListsDependantsWhoseOtherBlockersAreCompleted() {
        String ready = "2026-12-22:3";
        String waiting = "2026-12-22:4";
        String blockerDone = "2026-12-22:5";
        String blockerOpen = "2026-12-22:6";
        router = request -> {
            if (request.method().equals("GET")
                    && request.query() != null
                    && request.query().contains("fieldSelector")) {
                return new Reply(
                        200,
                        "{\"version\":1,\"items\":["
                                + "{\"id\":\"" + ready + "\",\"status\":\"unstarted\",\"blockedBy\":[\"" + ID + "\",\""
                                + blockerDone + "\"]},"
                                + "{\"id\":\"" + waiting + "\",\"status\":\"unstarted\",\"blockedBy\":[\"" + ID
                                + "\",\"" + blockerOpen + "\"]}"
                                + "]}");
            }
            if (request.method().equals("GET")) {
                return new Reply(
                        200,
                        "{\"version\":1,\"items\":["
                                + "{\"id\":\"" + ID + "\",\"status\":\"unstarted\"},"
                                + "{\"id\":\"" + blockerDone + "\",\"status\":\"completed\"},"
                                + "{\"id\":\"" + blockerOpen + "\",\"status\":\"started\"}"
                                + "]}");
            }
            return defaultReply(request);
        };

        int code = run("close", ID, "--reason", "done", "--summary", "s", "--files", "x");

        assertThat(code).isZero();
        JsonNode result = json(out.toString());
        assertThat(result.path("newlyUnblocked").size()).isEqualTo(1);
        assertThat(result.path("newlyUnblocked").get(0).asString()).isEqualTo(ready);
        assertThat(seen.stream()
                        .filter(s -> s.query() != null && s.query().contains("fieldSelector"))
                        .count())
                .isEqualTo(1);
        assertThat(seen.stream()
                        .filter(s -> s.path().equals(TASKS_PATH) && s.method().equals("GET"))
                        .count())
                .isEqualTo(2);
    }

    @Test
    void failedPatchStopsBeforeLeaseAndReportsItsStatus() {
        router = request -> request.method().equals("PATCH")
                ? new Reply(409, "{\"status\":409,\"code\":\"conflict\"}")
                : defaultReply(request);

        int code = run("close", ID, "--reason", "done", "--summary", "s", "--files", "x");

        assertThat(code).isEqualTo(3);
        assertThat(seen.stream().noneMatch(s -> s.method().equals("DELETE"))).isTrue();
    }

    @Test
    void unblockedByNeedsEveryOtherBlockerCompletedAndSkipsClosedDependants() {
        JsonNode dependants = json("{\"items\":["
                        + "{\"id\":\"a\",\"status\":\"unstarted\",\"blockedBy\":[\"x\",\"b\"]},"
                        + "{\"id\":\"c\",\"status\":\"completed\",\"blockedBy\":[\"x\"]},"
                        + "{\"id\":\"d\",\"status\":\"backlog\",\"blockedBy\":[\"x\",\"missing\"]}"
                        + "]}")
                .path("items");
        JsonNode all = json("{\"items\":[" + "{\"id\":\"b\",\"status\":\"completed\"}" + "]}")
                .path("items");

        assertThat(CloseCommand.unblockedBy("x", dependants, all)).containsExactly("a");
    }
}
