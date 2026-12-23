package org.taskplan.server.metrics;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.resttestclient.autoconfigure.AutoConfigureRestTestClient;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.client.RestTestClient;
import org.taskplan.server.TestDataDir;

/** The Prometheus endpoint exposes the server's meters after API traffic (PRD-technical.md, Observability). */
@SpringBootTest(webEnvironment = WebEnvironment.RANDOM_PORT)
@AutoConfigureRestTestClient
class MetricsEndpointTest {

    @DynamicPropertySource
    static void dataDir(DynamicPropertyRegistry registry) {
        TestDataDir.register(registry);
    }

    @Autowired
    RestTestClient http;

    @Test
    void keyMetersAreExportedAfterTraffic() {
        // a list of a registered type, and a read of an unregistered type (counted as "unknown")
        http.get()
                .uri("/api/v1/plans/root/task")
                .headers(headers -> headers.setBearerAuth(TestDataDir.ADMIN_TOKEN))
                .exchange()
                .expectStatus()
                .isOk();
        http.get()
                .uri("/api/v1/plans/root/no-such-type/x")
                .headers(headers -> headers.setBearerAuth(TestDataDir.ADMIN_TOKEN))
                .exchange()
                .expectStatus()
                .isNotFound();

        http.get()
                .uri("/actuator/prometheus")
                .headers(headers -> headers.setBearerAuth(TestDataDir.ADMIN_TOKEN))
                .exchange()
                .expectStatus()
                .isOk()
                .expectBody(String.class)
                .consumeWith(result -> {
                    String body = result.getResponseBody();
                    assertThat(body)
                            .contains("taskplan_api_requests_seconds_count{")
                            .contains("verb=\"list\"", "type=\"task\"", "status=\"200\"")
                            .contains("type=\"unknown\"", "verb=\"get\"", "status=\"404\"")
                            .contains("taskplan_watch_subscribers")
                            .contains("taskplan_revision_latest");
                });
    }
}
