package org.taskplan.cli.cmd;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.taskplan.cli.Main;
import picocli.CommandLine;

/** {@code taskplan context}: flags map to query parameters, and the id falls back to TASKPLAN_TASK. */
class ContextCommandTest {

    private static final String ID = "2026-12-22:1";

    private HttpServer server;
    private final List<String> paths = new CopyOnWriteArrayList<>();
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
        exchange.getRequestBody().readAllBytes();
        // The decoded path: the fake server sees ':' as typed, the request line carries %3A.
        paths.add(exchange.getRequestMethod() + " " + exchange.getRequestURI().getPath()
                + (exchange.getRequestURI().getRawQuery() == null
                        ? ""
                        : "?" + exchange.getRequestURI().getRawQuery()));
        byte[] bytes = "{\"predecessors\":[]}".getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(200, bytes.length);
        try (OutputStream body = exchange.getResponseBody()) {
            body.write(bytes);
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

    @Test
    void noOptionsSendsNoQuery() {
        int code = run("context", ID);

        assertThat(code).isZero();
        assertThat(paths).containsExactly("GET /api/v1/plans/p/task/" + ID + "/context");
        assertThat(out.toString()).isEqualTo("{\"predecessors\":[]}\n");
    }

    @Test
    void flagsMapToQueryParameters() {
        int code = run("context", ID, "--depth", "2", "--with-parents", "--status", "all", "--max-chars", "4000");

        assertThat(code).isZero();
        assertThat(paths)
                .containsExactly(
                        "GET /api/v1/plans/p/task/" + ID + "/context?depth=2&parents=true&status=all&maxChars=4000");
    }

    @Test
    void depthAllIsPassedThrough() {
        run("context", ID, "--depth", "all");

        assertThat(paths).containsExactly("GET /api/v1/plans/p/task/" + ID + "/context?depth=all");
    }

    @Test
    void shortIdIsExpanded() {
        run("context", ":7");

        assertThat(paths).hasSize(1);
        assertThat(paths.get(0)).matches("GET /api/v1/plans/p/task/\\d{4}-\\d{2}-\\d{2}:7/context");
    }

    @Test
    void idFallsBackToTaskplanTaskEnvironment() {
        assertThat(ContextCommand.resolveId(null, Map.of("TASKPLAN_TASK", ID))).isEqualTo(ID);
        assertThat(ContextCommand.resolveId("  ", Map.of("TASKPLAN_TASK", ID))).isEqualTo(ID);
        assertThat(ContextCommand.resolveId(":3", Map.of("TASKPLAN_TASK", ID))).isEqualTo(":3");
        assertThat(ContextCommand.resolveId(null, Map.of("TASKPLAN_TASK", " "))).isNull();
        assertThat(ContextCommand.resolveId(null, Map.of())).isNull();
    }

    @Test
    void missingIdAndEnvironmentIsAUsageError() {
        assumeTrue(System.getenv("TASKPLAN_TASK") == null, "TASKPLAN_TASK is set in the environment");
        int code = run("context");

        assertThat(code).isEqualTo(2);
        assertThat(err.toString()).contains("TASKPLAN_TASK");
        assertThat(paths).isEmpty();
    }

    @Test
    void queryIsEmptyWhenNothingIsGiven() {
        assertThat(ContextCommand.query(null, false, null, null)).isEmpty();
    }
}
