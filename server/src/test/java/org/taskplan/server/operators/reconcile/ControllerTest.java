package org.taskplan.server.operators.reconcile;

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
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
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
import org.taskplan.server.core.ResourceStore;
import org.taskplan.server.core.TypeCatalog;
import org.taskplan.server.operators.client.ApiClient.ListOptions;
import org.taskplan.server.operators.client.InProcessApiClient;
import org.taskplan.server.operators.client.SharedInformer;
import org.taskplan.server.operators.client.SharedInformer.Settings;
import org.taskplan.server.security.Authorizer;
import org.taskplan.server.security.Principal;
import org.taskplan.server.watch.WatchHub;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * The controller against the real server: a failed reconcile is retried until it succeeds, and of two replicas of one
 * operator only the leader reconciles, the other takes over after the leader's lease expires.
 */
@SpringBootTest(webEnvironment = WebEnvironment.RANDOM_PORT)
class ControllerTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    /** Runs as the break-glass admin: role-binding subjects cannot be {@code system} (see role-binding.json). */
    private static final Principal OPERATOR = Principal.user(Authorizer.BREAK_GLASS_ADMIN);

    private static final String TYPE = "reconcile-note";
    private static final Settings FAST = new Settings(Duration.ofMillis(50), null, Duration.ofMillis(20));
    /** Short enough for the failover test, long enough that a renewing leader never loses its lease. */
    private static final Duration TTL = Duration.ofSeconds(2);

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

    @Autowired
    ResourceStore store;

    private final HttpClient http = HttpClient.newHttpClient();
    private final List<AutoCloseable> closeables = new ArrayList<>();

    private String plan;
    private InProcessApiClient client;

    @BeforeEach
    void setUp() throws IOException, InterruptedException {
        plan = "reconcile-" + UUID.randomUUID().toString().substring(0, 8);
        ensure("POST", "/api/v1/plans", "{\"id\":\"" + plan + "\"}");
        ensure(
                "POST",
                "/api/v1/plans/root/type",
                "{\"id\":\"" + TYPE + "\",\"idStrategy\":\"name\",\"scope\":\"plan\"}");
        client = new InProcessApiClient(controller, hub, authorizer, types, plans, OPERATOR);
    }

    @AfterEach
    void tearDown() throws Exception {
        for (AutoCloseable closeable : closeables) {
            closeable.close();
        }
    }

    @Test
    void failedReconcileIsRetriedWithBackoffUntilItSucceeds() throws Exception {
        AtomicInteger attempts = new AtomicInteger();
        Controller<String> controller = new Controller<>(
                "retrying",
                key -> {
                    if (attempts.incrementAndGet() <= 2) {
                        throw new IllegalStateException("not yet");
                    }
                    return Result.done();
                },
                1,
                null,
                ControllerMetrics.NONE);
        closeables.add(controller);
        controller.start();
        controller.enqueue("key");

        awaitUntil(() -> attempts.get() >= 3);
        assertThat(attempts.get()).isEqualTo(3);
    }

    @Test
    void onlyTheLeaderReconcilesAndTheStandbyTakesOverAfterTheLeaseExpires() throws Exception {
        String operatorName = "reconcile-" + UUID.randomUUID().toString().substring(0, 8);
        SharedInformer<Resource> informer = informer();
        closeables.add(informer);

        Map<String, Set<String>> reconciledBy = new ConcurrentHashMap<>();
        LeaderElection electionA = election(operatorName, "replica-a");
        LeaderElection electionB = election(operatorName, "replica-b");
        Controller<String> a = replica("a", reconciledBy, informer, electionA);
        Controller<String> b = replica("b", reconciledBy, informer, electionB);
        informer.start(); // after the replicas registered their handlers
        awaitUntil(informer::hasSynced);
        a.start();
        awaitUntil(a::isLeading);
        b.start();

        createNote("first");
        awaitUntil(() -> reconciledBy.containsKey("first"));
        assertThat(reconciledBy.get("first")).containsOnly("a");
        assertThat(b.isLeading()).isFalse();

        // a crash: the leader stops renewing and does not release, so the standby waits for the TTL
        electionA.abandon();
        a.close();
        long crashed = System.nanoTime();
        awaitUntil(b::isLeading);
        assertThat(System.nanoTime() - crashed)
                .isGreaterThanOrEqualTo(Duration.ofSeconds(1).toNanos());

        createNote("second");
        awaitUntil(() -> reconciledBy.containsKey("second"));
        assertThat(reconciledBy.get("second")).containsOnly("b");
        b.close();
    }

    @Test
    void aGracefulCloseReleasesTheLeaseForAnImmediateTakeover() throws Exception {
        String operatorName = "reconcile-" + UUID.randomUUID().toString().substring(0, 8);
        LeaderElection first = election(operatorName, "first");
        LeaderElection second = election(operatorName, "second");

        assertThat(first.tick()).isTrue();
        assertThat(second.tick()).isFalse();
        first.release();
        assertThat(second.tick()).isTrue();
        assertThat(second.isLeading()).isTrue();
    }

    private Controller<String> replica(
            String id,
            Map<String, Set<String>> reconciledBy,
            SharedInformer<Resource> informer,
            LeaderElection election) {
        Controller<String> controller = new Controller<>(
                "replica-" + id,
                key -> {
                    reconciledBy
                            .computeIfAbsent(key, k -> ConcurrentHashMap.newKeySet())
                            .add(id);
                    return Result.done();
                },
                2,
                election,
                ControllerMetrics.NONE);
        controller.watch(informer, resource -> List.of(resource.id()));
        closeables.add(controller);
        return controller;
    }

    private LeaderElection election(String operatorName, String identity) {
        return new LeaderElection(client, plan, operatorName, identity, TTL, Clock.systemUTC());
    }

    private SharedInformer<Resource> informer() {
        ListOptions notes = new ListOptions(plan, TYPE, false, false, null, null, 500, null);
        return new SharedInformer<>(client, notes, resource -> resource, FAST);
    }

    private void createNote(String id) {
        ObjectNode body = JSON.createObjectNode();
        body.put("id", id);
        client.create(plan, TYPE, body);
    }

    /** Creates the object unless it exists: the context is shared between tests. */
    private void ensure(String method, String path, String body) throws IOException, InterruptedException {
        HttpResponse<String> response = http.send(
                HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                        .method(method, BodyPublishers.ofString(body))
                        .header("Authorization", "Bearer " + TestDataDir.ADMIN_TOKEN)
                        .header("Content-Type", "application/json")
                        .build(),
                BodyHandlers.ofString());
        assertThat(response.statusCode()).isIn(201, 409);
    }

    private static void awaitUntil(BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + Duration.ofSeconds(20).toNanos();
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline) {
                throw new AssertionError("condition not reached in time");
            }
            Thread.sleep(20);
        }
    }
}
