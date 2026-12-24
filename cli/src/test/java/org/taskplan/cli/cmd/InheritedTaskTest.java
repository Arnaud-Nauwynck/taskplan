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
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.taskplan.cli.Main;
import picocli.CommandLine;

/**
 * The task commands run in sub-plan {@code h.s} on a task owned by plan {@code h}, against a fake server that refuses
 * writes through the sub-plan with 409 {@code inherited_object}, as the real one does.
 */
class InheritedTaskTest {

    private static final String ID = "2026-12-22:1";
    private static final String TASK = "{\"id\":\"" + ID + "\",\"plan\":\"h\",\"version\":1,\"status\":\"unstarted\"}";
    private static final String INHERITED =
            "{\"status\":409,\"code\":\"inherited_object\",\"owningPlan\":\"h\",\"title\":\"Conflict\"}";

    private HttpServer server;
    /** {@code METHOD /plans/...} of every request. */
    private final List<String> seen = new CopyOnWriteArrayList<>();

    private final StringWriter out = new StringWriter();

    /** Whether the caller has no role in the parent plan {@code h}. */
    private volatile boolean parentForbidden;

    @Test
    void nextClaimPassesOverAnInheritedTaskTheCallerMayNotClaim() {
        parentForbidden = true;

        assertThat(run("next", "--claim")).isEqualTo(2);

        assertThat(out.toString()).contains("\"claimed\":null");
    }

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
        String method = exchange.getRequestMethod();
        String path = exchange.getRequestURI().getPath().replace("/api/v1", "");
        seen.add(method + " " + path);
        int status = method.equals("POST") ? 201 : 200;
        String body = TASK;
        if ((method.equals("PATCH") && path.startsWith("/plans/h.s/"))
                || (method.equals("POST") && path.equals("/plans/h.s/lease"))) {
            status = 409;
            body = INHERITED;
        } else if (parentForbidden && method.equals("POST") && path.equals("/plans/h/lease")) {
            status = 403;
            body = "{\"status\":403,\"code\":\"forbidden\",\"title\":\"Forbidden\"}";
        } else if (method.equals("GET") && path.endsWith("/task")) {
            body = "{\"items\":[" + TASK + "]}";
        }
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream os = exchange.getResponseBody()) {
            os.write(bytes);
        }
    }

    private int run(String... args) {
        String[] prefix = {"--server", "http://127.0.0.1:" + server.getAddress().getPort(), "--plan", "h.s"};
        String[] all = new String[prefix.length + args.length];
        System.arraycopy(prefix, 0, all, 0, prefix.length);
        System.arraycopy(args, 0, all, prefix.length, args.length);
        CommandLine cli = Main.newCommandLine();
        cli.setOut(new PrintWriter(out, true));
        cli.setErr(new PrintWriter(new StringWriter(), true));
        return cli.execute(all);
    }

    @Test
    void nextClaimLeasesAndStartsInThePlanOfTheListedTask() {
        assertThat(run("next", "--claim")).isZero();

        assertThat(seen).containsExactly("GET /plans/h.s/task", "POST /plans/h/lease", "PATCH /plans/h/task/" + ID);
    }

    @Test
    void claimMovesTheLeaseToTheOwningPlan() {
        assertThat(run("claim", ID)).isZero();

        assertThat(seen).containsExactly("POST /plans/h.s/lease", "POST /plans/h/lease", "PATCH /plans/h/task/" + ID);
    }

    @Test
    void unclaimReleasesAndCommentsInTheOwningPlan() {
        assertThat(run("unclaim", ID, "--comment", "handoff")).isZero();

        assertThat(seen)
                .containsExactly(
                        "PATCH /plans/h.s/task/" + ID,
                        "PATCH /plans/h/task/" + ID,
                        "DELETE /plans/h/lease/" + ID,
                        "POST /plans/h/comment");
    }

    @Test
    void closeWritesToTheOwningPlanAndLooksForUnblockedTasksFromTheSubPlan() {
        assertThat(run("close", ID, "--reason", "done", "--summary", "ok", "--files", "a", "--comment", "bye"))
                .isZero();

        assertThat(seen)
                .startsWith(
                        "PATCH /plans/h.s/task/" + ID,
                        "PATCH /plans/h/task/" + ID,
                        "POST /plans/h/comment",
                        "DELETE /plans/h/lease/" + ID,
                        "GET /plans/h.s/task");
    }

    @Test
    void updatePatchesAndCommentsInTheOwningPlan() {
        assertThat(run("update", ID, "--set", "title=x", "--comment", "why")).isZero();

        assertThat(seen)
                .containsExactly("PATCH /plans/h.s/task/" + ID, "PATCH /plans/h/task/" + ID, "POST /plans/h/comment");
    }
}
