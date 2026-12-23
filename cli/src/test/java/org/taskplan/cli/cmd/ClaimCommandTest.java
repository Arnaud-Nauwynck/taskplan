package org.taskplan.cli.cmd;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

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

/** {@code taskplan claim} and {@code unclaim} against a fake server: the calls, their order and their exit codes. */
class ClaimCommandTest {

    /** One request as the fake server saw it. */
    record Seen(String method, String path, String query, String body, Map<String, String> headers) {}

    /** A scripted response. */
    record Reply(int status, String body) {}

    private static final String ID = "2026-12-22:1";
    private static final String TASK_PATH = "/api/v1/plans/p/task/" + ID;
    private static final String LEASE_PATH = "/api/v1/plans/p/lease/" + ID;
    private static final String LEASES_PATH = "/api/v1/plans/p/lease";
    private static final String COMMENT_PATH = "/api/v1/plans/p/comment";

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
        Seen request = new Seen(
                exchange.getRequestMethod(),
                exchange.getRequestURI().getPath(),
                exchange.getRequestURI().getRawQuery(),
                body,
                headers);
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

    private static final String LEASE =
            "{\"id\":\"" + ID + "\",\"version\":1,\"resourceType\":\"task\",\"holder\":\"alice\","
                    + "\"ttl\":\"PT30M\",\"expireTime\":\"2026-12-22T10:30:00Z\"}";

    /** Lease created, task patched, lease read and patched: every route succeeds. */
    private static Reply happyReply(Seen request) {
        if (request.path().equals(LEASES_PATH) && request.method().equals("POST")) {
            return new Reply(201, LEASE);
        }
        if (request.path().equals(TASK_PATH) && request.method().equals("PATCH")) {
            return new Reply(200, "{\"id\":\"" + ID + "\",\"version\":3,\"status\":\"started\"}");
        }
        if (request.path().equals(LEASE_PATH) && request.method().equals("GET")) {
            return new Reply(200, LEASE);
        }
        if (request.path().equals(LEASE_PATH) && request.method().equals("PATCH")) {
            return new Reply(200, LEASE.replace("\"version\":1", "\"version\":2"));
        }
        if (request.method().equals("DELETE")) {
            return new Reply(204, null);
        }
        return new Reply(200, "{}");
    }

    private Seen only(String method, String path) {
        return seen.stream()
                .filter(s -> s.method().equals(method) && s.path().equals(path))
                .findFirst()
                .orElseThrow();
    }

    private static JsonNode json(String text) {
        return Json.mapper().readTree(text);
    }

    @Test
    void claimCreatesTheLeaseThenStartsTheTask() {
        router = ClaimCommandTest::happyReply;

        int code = run("claim", ID, "--ttl", "30m", "--agent", "bot");

        assertThat(code).isZero();
        assertThat(seen)
                .extracting(Seen::method, Seen::path)
                .containsExactly(
                        org.assertj.core.groups.Tuple.tuple("POST", LEASES_PATH),
                        org.assertj.core.groups.Tuple.tuple("PATCH", TASK_PATH));
        JsonNode lease = json(seen.get(0).body());
        assertThat(lease.path("id").asString()).isEqualTo(ID);
        assertThat(lease.path("resourceType").asString()).isEqualTo("task");
        assertThat(lease.path("ttl").asString()).isEqualTo("PT30M");
        assertThat(lease.path("agent").asString()).isEqualTo("bot");
        assertThat(json(seen.get(1).body()).path("status").asString()).isEqualTo("started");
        assertThat(seen.get(1).headers()).containsEntry("content-type", "application/merge-patch+json");
        assertThat(json(out.toString()).path("holder").asString()).isEqualTo("alice");
    }

    @Test
    void secondClaimIsExitThreeWithTheCurrentHolder() {
        router = request -> {
            if (request.method().equals("POST")) {
                return new Reply(409, "{\"status\":409,\"code\":\"already_exists\"}");
            }
            return happyReply(request);
        };

        int code = run("claim", ID);

        assertThat(code).isEqualTo(3);
        JsonNode problem = json(out.toString());
        assertThat(problem.path("code").asString()).isEqualTo("already_exists");
        assertThat(problem.path("lease").path("holder").asString()).isEqualTo("alice");
        assertThat(seen.stream().noneMatch(s -> s.method().equals("PATCH"))).isTrue();
    }

    @Test
    void failedStatusChangeReleasesTheNewLease() {
        router = request -> {
            if (request.path().equals(TASK_PATH)) {
                return new Reply(404, "{\"status\":404,\"code\":\"not_found\"}");
            }
            return happyReply(request);
        };

        int code = run("claim", ID);

        assertThat(code).isEqualTo(4);
        assertThat(only("DELETE", LEASE_PATH).path()).isEqualTo(LEASE_PATH);
    }

    @Test
    void renewPatchesTheTtlWithIfMatchOfTheStoredVersion() {
        router = ClaimCommandTest::happyReply;

        int code = run("claim", ID, "--renew", "--ttl", "2h");

        assertThat(code).isZero();
        Seen patch = only("PATCH", LEASE_PATH);
        assertThat(patch.headers()).containsEntry("if-match", "\"1\"");
        assertThat(json(patch.body()).path("ttl").asString()).isEqualTo("PT2H");
        assertThat(seen.stream().noneMatch(s -> s.path().equals(TASK_PATH))).isTrue();
        assertThat(json(out.toString()).path("version").asLong()).isEqualTo(2);
    }

    @Test
    void renewWithoutTtlKeepsTheStoredTtl() {
        router = ClaimCommandTest::happyReply;

        assertThat(run("claim", ID, "--renew")).isZero();

        assertThat(json(only("PATCH", LEASE_PATH).body()).path("ttl").asString())
                .isEqualTo("PT30M");
    }

    @Test
    void renewByAnotherHolderIsExitThree() {
        router = request -> request.method().equals("PATCH") && request.path().equals(LEASE_PATH)
                ? new Reply(409, "{\"status\":409,\"code\":\"conflict\"}")
                : happyReply(request);

        assertThat(run("claim", ID, "--renew")).isEqualTo(3);
    }

    @Test
    void unclaimPatchesStatusBeforeDeletingTheLeaseAndComments() {
        router = ClaimCommandTest::happyReply;

        int code = run("unclaim", ID, "--comment", "blocked on schema");

        assertThat(code).isZero();
        assertThat(seen)
                .extracting(Seen::method, Seen::path)
                .containsExactly(
                        org.assertj.core.groups.Tuple.tuple("PATCH", TASK_PATH),
                        org.assertj.core.groups.Tuple.tuple("DELETE", LEASE_PATH),
                        org.assertj.core.groups.Tuple.tuple("POST", COMMENT_PATH));
        assertThat(json(seen.get(0).body()).path("status").asString()).isEqualTo("unstarted");
        assertThat(json(seen.get(2).body()).path("body").asString()).isEqualTo("blocked on schema");
        assertThat(json(out.toString()).path("id").asString()).isEqualTo(ID);
    }

    @Test
    void unclaimToleratesAMissingLease() {
        router = request -> request.method().equals("DELETE")
                ? new Reply(404, "{\"status\":404,\"code\":\"not_found\"}")
                : happyReply(request);

        assertThat(run("unclaim", ID)).isZero();
    }

    @Test
    void unclaimByAnotherHolderStopsBeforeDeletingTheLease() {
        router = request -> request.method().equals("PATCH")
                ? new Reply(409, "{\"status\":409,\"code\":\"claimed_by_other\"}")
                : happyReply(request);

        assertThat(run("unclaim", ID)).isEqualTo(3);
        assertThat(seen.stream().noneMatch(s -> s.method().equals("DELETE"))).isTrue();
    }

    @Test
    void ttlAcceptsShorthandAndIsoAndRejectsOthers() {
        assertThat(ClaimCommand.toIsoDuration("30m")).isEqualTo("PT30M");
        assertThat(ClaimCommand.toIsoDuration("1d")).isEqualTo("PT24H");
        assertThat(ClaimCommand.toIsoDuration("PT90S")).isEqualTo("PT1M30S");
        assertThatThrownBy(() -> ClaimCommand.toIsoDuration("0m")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ClaimCommand.toIsoDuration("soon")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ClaimCommand.toIsoDuration("-5m")).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void badTtlIsInvalidInputWithoutAnyCall() {
        assertThat(run("claim", ID, "--ttl", "soon")).isEqualTo(5);
        assertThat(seen).isEmpty();
    }
}
