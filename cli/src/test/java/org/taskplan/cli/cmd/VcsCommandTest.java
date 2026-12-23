package org.taskplan.cli.cmd;

import static org.assertj.core.api.Assertions.assertThat;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.taskplan.cli.Main;
import org.taskplan.client.Json;
import picocli.CommandLine;
import tools.jackson.databind.JsonNode;

/** {@code taskplan vcs ...} against a fake server, and the commit-msg trailer helper on a temp file. */
class VcsCommandTest {

    /** One request as the fake server saw it. */
    record Seen(String method, String path, String body, String contentType) {}

    private HttpServer server;
    private final List<Seen> seen = new CopyOnWriteArrayList<>();

    private final StringWriter out = new StringWriter();
    private final StringWriter err = new StringWriter();

    @TempDir
    Path tmp;

    @BeforeEach
    void startServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            seen.add(new Seen(
                    exchange.getRequestMethod(),
                    exchange.getRequestURI().getPath(),
                    body,
                    exchange.getRequestHeaders().getFirst("Content-Type")));
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            byte[] reply = "{}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, reply.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(reply);
            }
            exchange.close();
        });
        server.start();
    }

    @AfterEach
    void stopServer() {
        server.stop(0);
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

    private static String recorded(String name) throws IOException {
        try (InputStream in = VcsCommandTest.class.getResourceAsStream("/github/webhook/" + name)) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    @Test
    void mergedPullRequestPostsTheCommentThenClosesTheTaskWithItsOutputs() throws IOException {
        Path payload = tmp.resolve("pr.json");
        Files.writeString(payload, recorded("pull_request_closed_merged.json"));

        int code = run("vcs", "github-event", "--event", "pull_request", payload.toString(), "--files", "README.md");

        assertThat(code).isZero();
        assertThat(seen).hasSize(2);
        Seen comment = seen.get(0);
        assertThat(comment.method()).isEqualTo("POST");
        assertThat(comment.path()).isEqualTo("/api/v1/plans/p/comment");
        assertThat(Json.mapper().readTree(comment.body()).path("task").asString())
                .isEqualTo("2026-12-19:123");

        Seen close = seen.get(1);
        assertThat(close.method()).isEqualTo("PATCH");
        assertThat(close.path()).isEqualTo("/api/v1/plans/p/task/2026-12-19:124");
        assertThat(close.contentType()).isEqualTo("application/merge-patch+json");
        JsonNode patch = Json.mapper().readTree(close.body());
        assertThat(patch.path("status").asString()).isEqualTo("completed");
        assertThat(patch.path("closeReason").asString()).isEqualTo("done");
        assertThat(patch.path("outputSummary").asString()).startsWith("Add greeting endpoint");
        assertThat(patch.path("outputFiles").get(0).asString()).isEqualTo("README.md");
        assertThat(patch.path("outputRefs").get(0).path("kind").asString()).isEqualTo("pullRequest");
        assertThat(patch.path("outputRefs").get(0).path("ref").asString())
                .isEqualTo("https://github.com/octo/hello/pull/42");

        assertThat(out.toString()).contains("\"applied\"").contains("2026-12-19:124");
    }

    @Test
    void pushPostsOneCommentPerTaskplanCommitAndNoPatch() throws IOException {
        Path payload = tmp.resolve("push.json");
        Files.writeString(payload, recorded("push_with_trailers.json"));

        int code = run("vcs", "github-event", "--event", "push", payload.toString());

        assertThat(code).isZero();
        assertThat(seen).hasSize(1);
        assertThat(seen.get(0).method()).isEqualTo("POST");
        assertThat(seen.get(0).path()).isEqualTo("/api/v1/plans/p/comment");
    }

    @Test
    void unsupportedEventIsInvalidInputAndSendsNothing() throws IOException {
        Path payload = tmp.resolve("push.json");
        Files.writeString(payload, recorded("push_with_trailers.json"));

        int code = run("vcs", "github-event", "--event", "issues", payload.toString());

        assertThat(code).isNotZero();
        assertThat(seen).isEmpty();
    }

    @Test
    void trailerCommandAddsTheTaskTrailerOnceToTheMessageFile() throws IOException {
        Path message = tmp.resolve("COMMIT_EDITMSG");
        Files.writeString(message, "Add x\n");

        int first = run("vcs", "trailer", message.toString(), "--task", "2026-12-19:7");
        String afterFirst = Files.readString(message);
        int second = run("vcs", "trailer", message.toString(), "--task", "2026-12-19:7");

        assertThat(first).isZero();
        assertThat(second).isZero();
        assertThat(afterFirst).isEqualTo("Add x\n\nTaskplan: 2026-12-19:7\n");
        assertThat(Files.readString(message)).isEqualTo(afterFirst);
        assertThat(out.toString()).contains("\"changed\":false");
        assertThat(seen).isEmpty();
    }

    @Test
    void trailerCommandWithoutTaskIsInvalidInput() throws IOException {
        Path message = tmp.resolve("COMMIT_EDITMSG");
        Files.writeString(message, "Add x\n");

        int code = run("vcs", "trailer", message.toString());

        assertThat(code).isNotZero();
        assertThat(Files.readString(message)).isEqualTo("Add x\n");
    }
}
