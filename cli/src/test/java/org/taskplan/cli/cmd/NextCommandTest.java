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
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.function.Function;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.taskplan.cli.Main;
import org.taskplan.client.Json;
import picocli.CommandLine;
import tools.jackson.databind.JsonNode;

/** {@code taskplan next} against a fake server: the list query, the runner filter, the claim loop and its exit codes. */
class NextCommandTest {

    /** One request as the fake server saw it. */
    record Seen(String method, String path, String query, String body) {}

    /** A scripted response. */
    record Reply(int status, String body) {}

    private static final String TASKS = "/api/v1/plans/p/task";
    private static final String LEASES = "/api/v1/plans/p/lease";
    private static final String LEASE_PREFIX = "/api/v1/plans/p/lease/";
    private static final String TASK_PREFIX = "/api/v1/plans/p/task/";

    private HttpServer server;
    private final List<Seen> seen = new CopyOnWriteArrayList<>();
    private volatile Function<Seen, Reply> router = request -> new Reply(200, "{\"items\":[]}");

    private final StringWriter out = new StringWriter();
    private final StringWriter err = new StringWriter();

    @BeforeEach
    void startServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(Executors.newCachedThreadPool());
        server.createContext("/", this::handle);
        server.start();
    }

    @AfterEach
    void stopServer() {
        server.stop(0);
    }

    private void handle(HttpExchange exchange) throws IOException {
        String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        Seen request = new Seen(
                exchange.getRequestMethod(),
                exchange.getRequestURI().getPath(),
                exchange.getRequestURI().getRawQuery(),
                body);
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
        return runWith(out, err, args);
    }

    private int runWith(StringWriter stdout, StringWriter stderr, String... args) {
        String[] prefix = {"--server", "http://127.0.0.1:" + server.getAddress().getPort(), "--plan", "p"};
        String[] all = new String[prefix.length + args.length];
        System.arraycopy(prefix, 0, all, 0, prefix.length);
        System.arraycopy(args, 0, all, prefix.length, args.length);
        CommandLine cli = Main.newCommandLine();
        cli.setOut(new PrintWriter(stdout, true));
        cli.setErr(new PrintWriter(stderr, true));
        return cli.execute(all);
    }

    private static String task(String id, int priority) {
        return "{\"id\":\"" + id + "\",\"version\":1,\"status\":\"unstarted\",\"priority\":" + priority + "}";
    }

    private static String list(String... items) {
        return "{\"items\":[" + String.join(",", items) + "]}";
    }

    private static final String LEASE_409 =
            "{\"type\":\"about:blank\",\"title\":\"Conflict\",\"status\":409,\"reason\":\"already-held\"}";

    private Seen only(String method, String path) {
        return seen.stream()
                .filter(s -> s.method().equals(method) && s.path().equals(path))
                .findFirst()
                .orElseThrow();
    }

    private List<Seen> all(String method, String path) {
        return seen.stream()
                .filter(s -> s.method().equals(method) && s.path().equals(path))
                .toList();
    }

    private static JsonNode json(String text) {
        return Json.mapper().readTree(text);
    }

    @Test
    void listUsesReadySelectorOrderAndFilters() {
        router = request -> new Reply(200, list(task("2026-12-22:1", 0)));

        int code = run("next", "--limit", "3", "-l", "area=api", "--type", "epic");

        assertThat(code).isZero();
        Seen request = only("GET", TASKS);
        assertThat(request.query())
                .contains("labelSelector=ready%3Dtrue%2Carea%3Dapi")
                .contains("fieldSelector=kind%3Depic")
                .contains("sort=priority%2CcreatedTime")
                .contains("limit=3");
        assertThat(seen).hasSize(1);
    }

    @Test
    void listLeavesRunnerTasksOut() {
        router = request -> new Reply(
                200,
                list(
                        task("2026-12-22:1", 0),
                        "{\"id\":\"2026-12-22:2\",\"status\":\"unstarted\",\"workspaceSelector\":{\"pool\":\"gpu\"}}",
                        "{\"id\":\"2026-12-22:3\",\"status\":\"unstarted\",\"workspaceSelector\":{}}"));

        int code = run("next");

        assertThat(code).isZero();
        JsonNode items = json(out.toString()).get("items");
        assertThat(items).hasSize(2);
        assertThat(items.get(0).get("id").stringValue()).isEqualTo("2026-12-22:1");
        assertThat(items.get(1).get("id").stringValue()).isEqualTo("2026-12-22:3");
    }

    private static String runnerTask(String id) {
        return "{\"id\":\"" + id + "\",\"status\":\"unstarted\",\"workspaceSelector\":{\"pool\":\"gpu\"}}";
    }

    private static String page(String next, String... items) {
        return "{\"items\":[" + String.join(",", items) + "],\"continue\":"
                + (next == null ? "null" : "\"" + next + "\"") + "}";
    }

    @Test
    void listReadsFurtherPagesUntilTheLimitIsFilled() {
        router = request -> request.query().contains("continue=t1")
                ? new Reply(200, page("t2", task("2026-12-22:3", 0)))
                : new Reply(200, page("t1", runnerTask("2026-12-22:1"), task("2026-12-22:2", 0)));

        int code = run("next", "--limit", "2");

        assertThat(code).isZero();
        JsonNode result = json(out.toString());
        assertThat(result.get("items")).hasSize(2);
        assertThat(result.get("continue").stringValue()).isEqualTo("t2");
        assertThat(all("GET", TASKS)).hasSize(2);
        assertThat(all("GET", TASKS).get(1).query()).contains("limit=1").contains("sort=priority%2CcreatedTime");
    }

    @Test
    void claimReadsPastAPageOfRunnerTasks() {
        router = request -> {
            if (request.method().equals("GET")) {
                return request.query().contains("continue=t1")
                        ? new Reply(200, page(null, task("2026-12-22:2", 1)))
                        : new Reply(200, page("t1", runnerTask("2026-12-22:1")));
            }
            if (request.method().equals("POST")) {
                return new Reply(201, "{}");
            }
            return new Reply(200, "{\"id\":\"2026-12-22:2\",\"status\":\"started\"}");
        };

        int code = run("next", "--claim");

        assertThat(code).isZero();
        assertThat(json(out.toString()).get("id").stringValue()).isEqualTo("2026-12-22:2");
        assertThat(all("GET", TASKS)).hasSize(2);
        assertThat(json(only("POST", LEASES).body()).get("id").stringValue()).isEqualTo("2026-12-22:2");
    }

    @Test
    void invalidLabelIsAUsageError() {
        int code = run("next", "-l", "area");

        assertThat(code).isEqualTo(5);
        assertThat(seen).isEmpty();
    }

    @Test
    void claimLeasesTheFirstCandidateThatCanBeLeased() {
        router = request -> {
            if (request.method().equals("GET") && request.path().equals(TASKS)) {
                return new Reply(200, list(task("2026-12-22:1", 1), task("2026-12-22:2", 1)));
            }
            if (request.method().equals("POST") && request.path().equals(LEASES)) {
                String id = json(request.body()).get("id").stringValue();
                return id.equals("2026-12-22:1")
                        ? new Reply(409, LEASE_409)
                        : new Reply(201, "{\"id\":\"" + id + "\"}");
            }
            if (request.method().equals("PATCH")) {
                return new Reply(200, "{\"id\":\"2026-12-22:2\",\"version\":3,\"status\":\"started\"}");
            }
            return new Reply(200, "{}");
        };

        int code = run("next", "--claim", "--agent", "bot");

        assertThat(code).isZero();
        assertThat(json(out.toString()).get("status").stringValue()).isEqualTo("started");
        // the shuffle decides whether :1 is tried first; either way :2 is the one that gets leased
        assertThat(all("POST", LEASES)).hasSizeBetween(1, 2);
        assertThat(json(only("POST", LEASES).body()).get("agent").stringValue()).isEqualTo("bot");
        assertThat(only("PATCH", TASK_PREFIX + "2026-12-22:2").body()).contains("started");
        assertThat(all("DELETE", LEASE_PREFIX + "2026-12-22:2")).isEmpty();
    }

    @Test
    void claimReleasesTheLeaseWhenTheStatusChangeFails() {
        router = request -> {
            if (request.method().equals("GET")) {
                return new Reply(200, list(task("2026-12-22:1", 1)));
            }
            if (request.method().equals("POST")) {
                return new Reply(201, "{\"id\":\"2026-12-22:1\"}");
            }
            if (request.method().equals("PATCH")) {
                return new Reply(503, "{\"status\":503}");
            }
            return new Reply(204, null);
        };

        int code = run("next", "--claim");

        assertThat(code).isEqualTo(7);
        assertThat(only("DELETE", LEASE_PREFIX + "2026-12-22:1")).isNotNull();
    }

    @Test
    void nothingReadyPrintsNullAndExitsTwo() {
        router = request -> new Reply(200, list());

        int code = run("next", "--claim");

        assertThat(code).isEqualTo(2);
        assertThat(out.toString().strip()).isEqualTo("{\"claimed\":null}");
        assertThat(all("GET", TASKS)).hasSize(1);
        assertThat(all("POST", LEASES)).isEmpty();
    }

    @Test
    void claimRelistsOnceWhenEveryCandidateOfTheFirstRoundLost() {
        int[] lists = {0};
        router = request -> {
            if (request.method().equals("GET")) {
                lists[0]++;
                return lists[0] == 1
                        ? new Reply(200, list(task("2026-12-22:1", 1)))
                        : new Reply(200, list(task("2026-12-22:1", 1), task("2026-12-22:2", 2)));
            }
            if (request.method().equals("POST")) {
                String id = json(request.body()).get("id").stringValue();
                return id.equals("2026-12-22:1") ? new Reply(409, LEASE_409) : new Reply(201, "{}");
            }
            return new Reply(200, "{\"id\":\"2026-12-22:2\",\"status\":\"started\"}");
        };

        int code = run("next", "--claim", "--limit", "1");

        assertThat(code).isZero();
        assertThat(all("GET", TASKS)).hasSize(2);
        assertThat(all("POST", LEASES)).hasSize(2);
        assertThat(json(out.toString()).get("id").stringValue()).isEqualTo("2026-12-22:2");
    }

    @Test
    void shuffleKeepsEveryItemAndDoesNotChangeTheInput() {
        List<JsonNode> items = new ArrayList<>();
        for (int i = 0; i < 10; i++) {
            items.add(json(task("2026-12-22:" + i, 0)));
        }
        List<JsonNode> copy = List.copyOf(items);

        List<JsonNode> shuffled = NextCommand.shuffled(items, new Random(7));

        assertThat(shuffled).containsExactlyInAnyOrderElementsOf(copy);
        assertThat(items).containsExactlyElementsOf(copy);
    }

    /**
     * Twenty concurrent claimers on ten ready tasks, against a server that grants a lease with an atomic create: ten
     * distinct claims, ten exits with 2, and no task leased twice.
     */
    @Test
    void twentyConcurrentClaimersGetTenDistinctTasks() throws Exception {
        Map<String, String> leases = new ConcurrentHashMap<>();
        Set<String> ready = Collections.newSetFromMap(new ConcurrentHashMap<>());
        for (int i = 1; i <= 10; i++) {
            ready.add("2026-12-22:" + i);
        }
        router = request -> {
            if (request.method().equals("GET") && request.path().equals(TASKS)) {
                List<String> items = new ArrayList<>();
                for (String id : ready) {
                    if (!leases.containsKey(id)) {
                        items.add(task(id, 1));
                    }
                }
                return new Reply(200, list(items.toArray(String[]::new)));
            }
            if (request.method().equals("POST") && request.path().equals(LEASES)) {
                String id = json(request.body()).get("id").stringValue();
                if (leases.putIfAbsent(id, "bot") != null) {
                    return new Reply(409, LEASE_409);
                }
                return new Reply(201, "{\"id\":\"" + id + "\"}");
            }
            if (request.method().equals("PATCH")) {
                String id = request.path().substring(TASK_PREFIX.length());
                return new Reply(200, "{\"id\":\"" + id + "\",\"status\":\"started\"}");
            }
            return new Reply(204, null);
        };

        ExecutorService pool = Executors.newFixedThreadPool(20);
        try {
            List<Future<Integer>> codes = new ArrayList<>();
            List<StringWriter> outs = new ArrayList<>();
            for (int i = 0; i < 20; i++) {
                StringWriter stdout = new StringWriter();
                outs.add(stdout);
                codes.add(pool.submit(() -> runWith(stdout, new StringWriter(), "next", "--claim")));
            }
            List<Integer> exitCodes = new ArrayList<>();
            for (Future<Integer> future : codes) {
                exitCodes.add(future.get());
            }
            assertThat(exitCodes).containsOnly(0, 2).hasSize(20);
            assertThat(exitCodes.stream().filter(c -> c == 2).count()).isEqualTo(10);
            assertThat(leases).hasSize(10);
            Set<String> claimed = new HashSet<>();
            for (StringWriter stdout : outs) {
                String text = stdout.toString().strip();
                if (!text.contains("\"claimed\":null")) {
                    claimed.add(json(text).get("id").stringValue());
                }
            }
            assertThat(claimed).hasSize(10).isEqualTo(leases.keySet());
        } finally {
            pool.shutdownNow();
        }
    }
}
