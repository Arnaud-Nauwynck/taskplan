package org.taskplan.server.api;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.resttestclient.autoconfigure.AutoConfigureRestTestClient;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.client.RestTestClient;
import org.taskplan.server.TestDataDir;
import org.taskplan.server.core.ResourceStore;

@SpringBootTest(webEnvironment = WebEnvironment.RANDOM_PORT)
@AutoConfigureRestTestClient
class AdminSnapshotEndpointTest {

    @DynamicPropertySource
    static void dataDir(DynamicPropertyRegistry registry) {
        TestDataDir.register(registry);
    }

    @Autowired
    RestTestClient http;

    @Autowired
    ResourceStore store;

    @Test
    void adminSnapshotAnswersTheRevisionItCovers() {
        http.post()
                .uri("/api/v1/admin/snapshot")
                .headers(headers -> headers.setBearerAuth(TestDataDir.ADMIN_TOKEN))
                .exchange()
                .expectStatus()
                .isOk()
                .expectBody()
                .jsonPath("$.revision")
                .isEqualTo(Math.toIntExact(store.currentRevision()));
    }

    @Test
    void snapshotNeedsAToken() {
        http.post().uri("/api/v1/admin/snapshot").exchange().expectStatus().isUnauthorized();
    }
}
