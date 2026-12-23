package org.taskplan.server.api;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpResponse.BodyHandlers;
import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;
import org.taskplan.server.TaskplanServer;
import org.taskplan.server.TestDataDir;

/** An open MCP stream must not hold up the server's graceful shutdown. */
class McpShutdownTest {

    @Test
    @SuppressWarnings("try") // the test closes the context itself, inside the try block
    void shutdownEndsOpenStreams(@TempDir Path dataDir) throws Exception {
        // Its own server, not a cached test context: the test closes it.
        try (ConfigurableApplicationContext context = new SpringApplicationBuilder(TaskplanServer.class)
                        .run(
                                "--server.port=0",
                                "--taskplan.data-dir=" + dataDir,
                                "--taskplan.security.bootstrap-token=" + TestDataDir.ADMIN_TOKEN);
                HttpClient http = HttpClient.newHttpClient()) {
            int port = ((WebServerApplicationContext) context).getWebServer().getPort();
            HttpRequest request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/mcp"))
                    .header("Authorization", "Bearer " + TestDataDir.ADMIN_TOKEN)
                    .header("Accept", "text/event-stream")
                    .GET()
                    .build();
            HttpResponse<Stream<String>> response = http.send(request, BodyHandlers.ofLines());
            assertThat(response.statusCode()).isEqualTo(200);
            try (Stream<String> lines = response.body()) {
                CompletableFuture<Long> ended = CompletableFuture.supplyAsync(lines::count);

                long start = System.nanoTime();
                context.close();

                // Without ending the stream, close() waits out the whole shutdown phase timeout (30 s).
                assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(10));
                // The client's stream is over: at its end, or cut with the connection as the server stops.
                ended.handle((count, failure) -> count).get(10, TimeUnit.SECONDS);
            }
        }
    }
}
