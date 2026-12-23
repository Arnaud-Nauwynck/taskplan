package org.taskplan.server.operators.client;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse.BodyHandlers;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.taskplan.client.api.ApiClient;
import org.taskplan.client.api.ApiClient.ApiWatch;
import org.taskplan.client.api.ApiClient.ListOptions;
import org.taskplan.client.api.ApiClient.WatchOptions;
import org.taskplan.client.api.ApiException;
import org.taskplan.client.api.GoneException;
import org.taskplan.client.api.ListPage;
import org.taskplan.client.api.WatchItem;
import org.taskplan.client.informer.SharedInformer;
import org.taskplan.client.model.Resource;
import org.taskplan.server.TestDataDir;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * The contract of the client library's {@link ApiClient} and informer, against a real server. The one suite runs over HTTP
 * ({@link HttpClientContractTest}) and in-process ({@link InProcessClientContractTest}), so both transports behave alike.
 */
@SpringBootTest(webEnvironment = WebEnvironment.RANDOM_PORT)
abstract class ClientContractTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final String TYPE = "contract-note";
    private static final Duration WAIT = Duration.ofSeconds(20);

    @DynamicPropertySource
    static void dataDir(DynamicPropertyRegistry registry) {
        TestDataDir.register(registry);
    }

    @LocalServerPort
    int port;

    /** Each test works in a plan of its own. */
    private String plan;

    private ApiClient client;

    /** The client under test, acting as the bootstrap admin. */
    abstract ApiClient createClient();

    @BeforeEach
    void setUp() throws IOException, InterruptedException {
        plan = "contract-" + UUID.randomUUID().toString().substring(0, 8);
        ensure("/api/v1/plans", "{\"id\":\"" + plan + "\"}");
        ensure("/api/v1/plans/root/type", "{\"id\":\"" + TYPE + "\",\"idStrategy\":\"name\",\"scope\":\"plan\"}");
        client = createClient();
    }

    @AfterEach
    void closeClient() throws Exception {
        if (client instanceof AutoCloseable closeable) {
            closeable.close();
        }
    }

    private void ensure(String path, String body) throws IOException, InterruptedException {
        try (HttpClient http = HttpClient.newHttpClient()) {
            int status = http.send(
                            HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                                    .POST(BodyPublishers.ofString(body))
                                    .header("Authorization", "Bearer " + TestDataDir.ADMIN_TOKEN)
                                    .header("Content-Type", "application/json")
                                    .build(),
                            BodyHandlers.ofString())
                    .statusCode();
            assertThat(status).isIn(201, 409);
        }
    }

    @Test
    void createsGetsPatchesAndDeletes() {
        Resource created = client.create(plan, TYPE, note("a", "red"));
        assertThat(created.id()).isEqualTo("a");
        assertThat(created.plan()).isEqualTo(plan);
        assertThat(client.get(plan, TYPE, "a").additionalProperties()).containsEntry("title", "note a");

        Resource patched = client.patch(plan, TYPE, "a", colorPatch("blue"), created.version());
        assertThat(patched.labels()).containsEntry("color", "blue");
        assertThat(patched.version()).isGreaterThan(created.version());

        assertThat(client.delete(plan, TYPE, "a", patched.version()).id()).isEqualTo("a");
        assertStatus(404, () -> client.get(plan, TYPE, "a"));
    }

    @Test
    void refusalsCarryTheHttpStatus() {
        Resource created = client.create(plan, TYPE, note("a", "red"));
        client.patch(plan, TYPE, "a", colorPatch("blue"), null);

        assertStatus(409, () -> client.create(plan, TYPE, note("a", "red")));
        assertStatus(409, () -> client.patch(plan, TYPE, "a", colorPatch("green"), created.version()));
        assertStatus(404, () -> client.get(plan, TYPE, "missing"));
    }

    @Test
    void listsEveryPageAtOneVersionAndFiltersByLabel() {
        for (int i = 0; i < 5; i++) {
            client.create(plan, TYPE, note("n" + i, i % 2 == 0 ? "red" : "blue"));
        }
        List<String> ids = new ArrayList<>();
        String token = null;
        do {
            ListPage page = client.list(new ListOptions(plan, TYPE, false, null, null, 2, token));
            assertThat(page.items()).hasSizeLessThanOrEqualTo(2);
            assertThat(page.version()).isPositive();
            page.items().forEach(item -> ids.add(item.id()));
            token = page.continueToken();
        } while (token != null);

        assertThat(ids).containsExactlyInAnyOrder("n0", "n1", "n2", "n3", "n4");
        assertThat(client.list(new ListOptions(plan, TYPE, false, "color=blue", null, 0, null))
                        .items())
                .extracting(Resource::id)
                .containsExactlyInAnyOrder("n1", "n3");
    }

    @Test
    void watchDeliversTheChangesAfterAVersionInOrder() throws InterruptedException {
        long since = client.list(ListOptions.of(plan, TYPE)).version();
        client.create(plan, TYPE, note("a", "red"));
        try (ApiWatch watch = client.watch(WatchOptions.of(plan, TYPE, since))) {
            client.patch(plan, TYPE, "a", colorPatch("blue"), null);
            client.delete(plan, TYPE, "a", null);

            List<String> events = new ArrayList<>();
            long version = since;
            long deadline = System.nanoTime() + WAIT.toNanos();
            while (events.size() < 3 && System.nanoTime() < deadline) {
                if (watch.next(Duration.ofMillis(100)) instanceof WatchItem.Change change) {
                    assertThat(change.version()).isGreaterThan(version);
                    version = change.version();
                    events.add(change.type() + " " + change.object().id());
                }
            }
            assertThat(events).containsExactly("ADDED a", "MODIFIED a", "DELETED a");
        }
    }

    @Test
    void watchFromAVersionAheadOfTheServerIsGone() {
        assertThatThrownBy(() -> client.watch(WatchOptions.of(plan, TYPE, Long.MAX_VALUE / 2))
                        .next(WAIT))
                .isInstanceOf(GoneException.class);
    }

    @Test
    void informerCacheFollowsTheServer() {
        for (int i = 0; i < 4; i++) {
            client.create(plan, TYPE, note("seed" + i, "red"));
        }
        SharedInformer.Settings fast =
                new SharedInformer.Settings(Duration.ofMillis(50), null, Duration.ofMillis(20), Duration.ofMillis(100));
        ListOptions options = new ListOptions(plan, TYPE, false, null, null, 3, null);
        try (SharedInformer<Resource> informer = new SharedInformer<>(client, options, r -> r, fast)) {
            informer.start();
            awaitUntil(informer::hasSynced);
            assertThat(informer.list()).hasSize(4);

            client.create(plan, TYPE, note("later", "blue"));
            client.patch(plan, TYPE, "seed0", colorPatch("green"), null);
            client.delete(plan, TYPE, "seed1", null);

            awaitUntil(() -> versions(informer.list())
                    .equals(versions(client.list(ListOptions.of(plan, TYPE)).items())));
        }
    }

    private static Map<String, Long> versions(List<Resource> resources) {
        Map<String, Long> versions = new HashMap<>();
        resources.forEach(resource -> versions.put(resource.id(), resource.version()));
        return versions;
    }

    private static void assertStatus(int status, Runnable call) {
        assertThatThrownBy(call::run)
                .isInstanceOfSatisfying(
                        ApiException.class, e -> assertThat(e.status()).isEqualTo(status));
    }

    private static void awaitUntil(BooleanSupplier condition) {
        long deadline = System.nanoTime() + WAIT.toNanos();
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline) {
                throw new AssertionError("condition not reached within " + WAIT);
            }
            try {
                Thread.sleep(10);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AssertionError("interrupted while waiting", e);
            }
        }
    }

    private static ObjectNode note(String id, String color) {
        ObjectNode body = JSON.createObjectNode();
        body.put("id", id);
        body.putObject("labels").put("color", color);
        body.put("title", "note " + id);
        return body;
    }

    private static ObjectNode colorPatch(String color) {
        ObjectNode patch = JSON.createObjectNode();
        patch.putObject("labels").put("color", color);
        return patch;
    }
}
