package org.taskplan.server.operators.ready;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse;
import java.net.http.HttpResponse.BodyHandlers;
import java.time.Clock;
import java.time.Duration;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.taskplan.server.TestDataDir;
import org.taskplan.server.api.ResourceController;
import org.taskplan.server.core.Plans;
import org.taskplan.server.core.Resource;
import org.taskplan.server.core.ResourceKey;
import org.taskplan.server.core.TypeCatalog;
import org.taskplan.server.operators.client.InProcessApiClient;
import org.taskplan.server.security.Authorizer;
import org.taskplan.server.security.Principal;
import org.taskplan.server.watch.WatchHub;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * The ready-label operator on a task tree that is not in the root plan: its informers see the sub-plan's tasks, so the index
 * holds them, their edges, and their {@code ready} label is computed.
 */
@SpringBootTest(webEnvironment = WebEnvironment.RANDOM_PORT)
class ReadyLabelOperatorSubPlanTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    /** Runs as the break-glass admin: role-binding subjects cannot be {@code system} (see role-binding.json). */
    private static final Principal OPERATOR = Principal.user(Authorizer.BREAK_GLASS_ADMIN);

    @DynamicPropertySource
    static void dataDir(DynamicPropertyRegistry registry) {
        TestDataDir.register(registry);
    }

    @LocalServerPort
    int port;

    @Autowired
    ResourceController controller;

    @Autowired
    WatchHub hub;

    @Autowired
    Authorizer authorizer;

    @Autowired
    TypeCatalog types;

    @Autowired
    Plans plans;

    private final HttpClient http = HttpClient.newHttpClient();
    private InProcessApiClient client;
    private ReadyLabelOperator operator;
    private String child;

    @BeforeEach
    void setUp() throws IOException, InterruptedException {
        client = new InProcessApiClient(controller, hub, authorizer, types, plans, OPERATOR);
        child = "root.ready-" + UUID.randomUUID().toString().substring(0, 8);
        HttpResponse<String> response = http.send(
                HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api/v1/plans"))
                        .method("POST", BodyPublishers.ofString("{\"id\":\"" + child + "\"}"))
                        .header("Authorization", "Bearer " + TestDataDir.ADMIN_TOKEN)
                        .header("Content-Type", "application/json")
                        .build(),
                BodyHandlers.ofString());
        assertThat(response.statusCode()).isEqualTo(201);
    }

    @AfterEach
    void tearDown() {
        if (operator != null) {
            operator.close();
        }
    }

    @Test
    void tasksOfASubPlanAreIndexedAndLabelledReady() {
        String first = createTask("first", "unstarted");
        String second = createTask("second", "unstarted", first);

        operator = new ReadyLabelOperator(client, new DagIndex(), Clock.systemUTC(), null);
        operator.start();

        awaitUntil(() -> operator.index().task(first).isPresent()
                && operator.index().task(second).isPresent());
        assertThat(operator.index().dependants(first)).containsExactly(second);
        awaitUntil(() -> "true".equals(readyLabel(first)));
        assertThat(readyLabel(second)).isNotEqualTo("true");

        // completing the first task readies the second one, through the sub-plan's edge
        client.patch(new ResourceKey(DagIndex.TASK_TYPE, child, first), statusPatch("completed"), null);
        // the label of the completed task is cleared by its own reconcile, which may run after the dependant's
        awaitUntil(() -> "true".equals(readyLabel(second)));
        awaitUntil(() -> !"true".equals(readyLabel(first)));
    }

    private String createTask(String title, String status, String... blockedBy) {
        ObjectNode body =
                JSON.createObjectNode().put("title", title).put("spec", "s").put("status", status);
        var array = body.putArray("blockedBy");
        for (String blocker : blockedBy) {
            array.add(blocker);
        }
        return client.create(child, DagIndex.TASK_TYPE, body).id();
    }

    private String readyLabel(String taskId) {
        Resource task = client.get(new ResourceKey(DagIndex.TASK_TYPE, child, taskId));
        return task.labels().get(ReadyRules.READY_LABEL);
    }

    private static ObjectNode statusPatch(String status) {
        ObjectNode patch = JSON.createObjectNode().put("status", status).put("closeReason", "done");
        patch.put("outputSummary", "done in the sub-plan test");
        patch.putArray("outputFiles");
        return patch;
    }

    private static void awaitUntil(BooleanSupplier condition) {
        long deadline = System.nanoTime() + Duration.ofSeconds(20).toNanos();
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline) {
                throw new AssertionError("condition not reached within 20 s");
            }
            try {
                Thread.sleep(10);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AssertionError("interrupted while waiting", e);
            }
        }
    }
}
