package org.taskplan.operator;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.taskplan.client.api.ApiClient;
import org.taskplan.client.api.ApiClient.ListOptions;
import org.taskplan.client.informer.SharedInformer;
import org.taskplan.client.model.Resource;

class ControllerTest {

    private static final String PLAN = "root";
    private static final String TYPE = "greeting";
    private static final SharedInformer.Settings FAST =
            new SharedInformer.Settings(Duration.ofMillis(20), null, Duration.ofMillis(5), Duration.ofMillis(20));

    private final FakeLeaseApi api = new FakeLeaseApi(Clock.systemUTC());
    private final List<Controller<ResourceKey>> controllers = new ArrayList<>();
    private final List<SharedInformer<Resource>> informers = new ArrayList<>();

    @AfterEach
    void tearDown() {
        controllers.forEach(Controller::close);
        informers.forEach(SharedInformer::close);
    }

    private SharedInformer<Resource> informer(ApiClient client) {
        SharedInformer<Resource> informer =
                new SharedInformer<>(client, ListOptions.of(PLAN, TYPE), resource -> resource, FAST);
        informers.add(informer);
        return informer;
    }

    private static Collection<ResourceKey> keysOf(Resource resource) {
        return List.of(ResourceKey.of(resource));
    }

    @Test
    void reconcilesEveryCachedObjectOnceItLeads() {
        api.put(PLAN, TYPE, "a");
        api.put(PLAN, TYPE, "b");
        Set<String> reconciled = ConcurrentHashMap.newKeySet();
        ApiClient client = api.as("operator");

        Controller<ResourceKey> controller = Controller.<ResourceKey>builder("hello", key -> {
                    reconciled.add(key.id());
                    return Reconciler.Result.done();
                })
                .workers(2)
                .build();
        controllers.add(controller);
        controller.watch(informer(client), ControllerTest::keysOf);
        controller.start();

        awaitTrue(() -> reconciled.equals(Set.of("a", "b")));
        assertThat(controller.isLeader()).isTrue();
    }

    @Test
    void aFailingReconcileIsRetriedWithBackoff() {
        api.put(PLAN, TYPE, "a");
        AtomicInteger calls = new AtomicInteger();
        ApiClient client = api.as("operator");

        Controller<ResourceKey> controller = Controller.<ResourceKey>builder("retry", key -> {
                    if (calls.incrementAndGet() == 1) {
                        throw new IllegalStateException("transient");
                    }
                    return Reconciler.Result.done();
                })
                .workers(1)
                .build();
        controllers.add(controller);
        controller.watch(informer(client), ControllerTest::keysOf);
        controller.start();

        awaitTrue(() -> calls.get() >= 2);
    }

    @Test
    void requeueAfterReconcilesAgain() {
        api.put(PLAN, TYPE, "a");
        AtomicInteger calls = new AtomicInteger();
        ApiClient client = api.as("operator");

        Controller<ResourceKey> controller = Controller.<ResourceKey>builder("later", key -> {
                    calls.incrementAndGet();
                    return calls.get() == 1
                            ? Reconciler.Result.requeueAfter(Duration.ofMillis(20))
                            : Reconciler.Result.done();
                })
                .workers(1)
                .build();
        controllers.add(controller);
        controller.watch(informer(client), ControllerTest::keysOf);
        controller.start();

        awaitTrue(() -> calls.get() >= 2);
    }

    @Test
    void onlyTheLeaderOfTheOperatorReconciles() {
        api.put(PLAN, TYPE, "a");
        AtomicInteger callsLeader = new AtomicInteger();
        AtomicInteger callsFollower = new AtomicInteger();
        Duration ttl = Duration.ofSeconds(30);

        Controller<ResourceKey> leader = Controller.<ResourceKey>builder("ha", key -> {
                    callsLeader.incrementAndGet();
                    return Reconciler.Result.done();
                })
                .workers(1)
                .leaderElection(api.as("replica-1"), ttl)
                .build();
        controllers.add(leader);
        leader.watch(informer(api.as("replica-1")), ControllerTest::keysOf);
        leader.start();
        awaitTrue(leader::isLeader);
        awaitTrue(() -> callsLeader.get() >= 1);

        Controller<ResourceKey> follower = Controller.<ResourceKey>builder("ha", key -> {
                    callsFollower.incrementAndGet();
                    return Reconciler.Result.done();
                })
                .workers(1)
                .leaderElection(api.as("replica-2"), ttl)
                .build();
        controllers.add(follower);
        follower.watch(informer(api.as("replica-2")), ControllerTest::keysOf);
        follower.start();

        assertThat(api.holderOf("operator.ha")).isEqualTo("replica-1");
        assertThat(follower.isLeader()).isFalse();
        assertThat(callsFollower.get()).isZero();
    }

    @Test
    void watchAfterStartIsRejected() {
        ApiClient client = api.as("operator");
        Controller<ResourceKey> controller = Controller.<ResourceKey>builder("late", key -> Reconciler.Result.done())
                .build();
        controllers.add(controller);
        controller.start();

        org.assertj.core.api.Assertions.assertThatThrownBy(
                        () -> controller.watch(informer(client), ControllerTest::keysOf))
                .isInstanceOf(IllegalStateException.class);
    }

    private static void awaitTrue(BooleanSupplier condition) {
        long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline) {
                throw new AssertionError("condition not reached in time");
            }
            try {
                Thread.sleep(5);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AssertionError(e);
            }
        }
    }
}
