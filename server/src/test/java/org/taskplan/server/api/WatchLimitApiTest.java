package org.taskplan.server.api;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpResponse.BodyHandlers;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.taskplan.server.TestDataDir;

/**
 * The per-principal limit of watch streams (PRD.md, Limits), over HTTP. It registers its own properties: the shared test
 * properties turn the rate limits off.
 */
@SpringBootTest(webEnvironment = WebEnvironment.RANDOM_PORT)
class WatchLimitApiTest {

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        TestDataDir.register(registry);
        registry.add("taskplan.rate-limit.enabled", () -> "true");
        registry.add("taskplan.rate-limit.watches-per-principal", () -> "1");
    }

    @LocalServerPort
    int port;

    @Test
    void aStreamOverTheLimitIsRefusedWith429AndRetryAfter() throws Exception {
        HttpRequest watch = HttpRequest.newBuilder(
                        URI.create("http://localhost:" + port + "/api/v1/plans/root/task?watch=true&timeoutSeconds=10"))
                .header("Authorization", "Bearer " + TestDataDir.ADMIN_TOKEN)
                .build();
        try (HttpClient client = HttpClient.newHttpClient()) {
            HttpResponse<InputStream> first = client.send(watch, BodyHandlers.ofInputStream());
            InputStream stream = first.body();
            try {
                assertThat(first.statusCode()).isEqualTo(200);

                HttpResponse<String> second = client.send(watch, BodyHandlers.ofString());

                assertThat(second.statusCode()).isEqualTo(429);
                assertThat(second.headers().firstValue("Retry-After")).isPresent();
                assertThat(second.body()).contains("too_many_requests");
            } finally {
                stream.close();
                client.shutdownNow();
            }
        }
    }
}
