package org.taskplan.cli;

import static org.assertj.core.api.Assertions.assertThat;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import picocli.CommandLine;

/** {@code taskplan show}: one HTTP call, with the include query when {@code --with} is given. */
class ShowCommandTest {

    private static final String TASK = "2026-12-22:1";
    private static final String BODY = "{\"task\":{\"id\":\"" + TASK + "\"},\"comments\":[]}";

    private HttpServer server;
    private final List<String> requests = new CopyOnWriteArrayList<>();
    private final StringWriter out = new StringWriter();
    private final StringWriter err = new StringWriter();

    @BeforeEach
    void startServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            // Decoded values: the client percent-encodes ':' and ',' in paths and query values.
            String query = exchange.getRequestURI().getQuery();
            requests.add(exchange.getRequestMethod() + " "
                    + exchange.getRequestURI().getPath() + (query == null ? "" : "?" + query));
            byte[] bytes = BODY.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        server.start();
    }

    @AfterEach
    void stopServer() {
        server.stop(0);
    }

    private int run(String... args) {
        CommandLine cli = Main.newCommandLine();
        cli.setOut(new PrintWriter(out, true));
        cli.setErr(new PrintWriter(err, true));
        return cli.execute(args);
    }

    private String[] base(String... rest) {
        List<String> args = new ArrayList<>(List.of(
                "--server", "http://127.0.0.1:" + server.getAddress().getPort(), "--plan", "acme.web", "show", TASK));
        args.addAll(List.of(rest));
        return args.toArray(String[]::new);
    }

    @Test
    void withIncludesMakesOneCallWithTheIncludeQuery() {
        int code = run(base("--with", "comments,deps"));

        assertThat(code).isZero();
        assertThat(requests).containsExactly("GET /api/v1/plans/acme.web/task/" + TASK + "?include=comments,deps");
        assertThat(out.toString().trim()).isEqualTo(BODY);
    }

    @Test
    void withoutIncludesIsAPlainGetOfTheTask() {
        int code = run(base());

        assertThat(code).isZero();
        assertThat(requests).containsExactly("GET /api/v1/plans/acme.web/task/" + TASK);
    }

    @Test
    void emptyWithIsRejectedBeforeAnyCall() {
        int code = run(base("--with", ""));

        assertThat(code).isNotZero();
        assertThat(requests).isEmpty();
    }
}
