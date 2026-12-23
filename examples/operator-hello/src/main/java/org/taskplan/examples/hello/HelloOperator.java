package org.taskplan.examples.hello;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import org.taskplan.client.Json;
import org.taskplan.client.api.ApiClient;
import org.taskplan.client.api.ApiClient.ListOptions;
import org.taskplan.client.api.ApiException;
import org.taskplan.client.http.HttpApiClient;
import org.taskplan.client.informer.SharedInformer;
import org.taskplan.client.model.Resource;
import org.taskplan.operator.Controller;
import org.taskplan.operator.Reconciler;
import org.taskplan.operator.ResourceKey;
import tools.jackson.databind.node.ObjectNode;

/**
 * The example operator of the Java SDK (README, "Operators"). It registers the type {@code greeting} in the root plan, then
 * for every {@code greeting} of the watched plan (and each one created later) it sets the label {@code greeted=true}. It
 * shows the whole loop: a typed client, an informer, a controller with leader election, and a level-based reconciler that
 * writes back through the public API.
 *
 * <p>Configuration (environment, or the same as arguments {@code <server> <plan>}):
 *
 * <ul>
 *   <li>{@code TASKPLAN_SERVER}: the server URL, default {@code http://localhost:8080}
 *   <li>{@code TASKPLAN_TOKEN}: a bearer token of a service account allowed to write {@code type}, {@code lease} in the root
 *       plan and {@code greeting} in the watched plan; optional on a server without security
 *   <li>{@code TASKPLAN_PLAN}: the plan whose greetings are labelled, default {@code root}
 * </ul>
 */
public final class HelloOperator {

    /** The operator name: its leader lease is {@code operator.hello} in the root plan. */
    static final String NAME = "hello";

    /** The type this operator registers and reconciles. */
    static final String TYPE = "greeting";

    /** The label this operator sets on each greeting. */
    static final String LABEL = "greeted";

    private HelloOperator() {}

    public static void main(String[] args) throws InterruptedException {
        String server = args.length > 0 ? args[0] : env("TASKPLAN_SERVER", "http://localhost:8080");
        String plan = args.length > 1 ? args[1] : env("TASKPLAN_PLAN", "root");
        String token = System.getenv("TASKPLAN_TOKEN");

        AutoCloseable operator = start(server, plan, token);
        System.err.println("operator " + NAME + " running against " + server + ", plan " + plan);

        CountDownLatch stop = new CountDownLatch(1);
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            try {
                operator.close();
            } catch (Exception e) {
                System.err.println("operator " + NAME + " did not stop cleanly: " + e);
            }
            stop.countDown();
        }));
        stop.await();
    }

    /**
     * Registers the type and starts the operator against {@code server}; closing the result stops it and releases its
     * leader lease.
     */
    static AutoCloseable start(String server, String plan, String token) {
        HttpApiClient api = HttpApiClient.builder(server)
                .token(token)
                .userAgent("taskplan-example-operator-hello")
                .build();
        ensureType(api);

        SharedInformer<Resource> informer = new SharedInformer<>(
                api, ListOptions.of(plan, TYPE), resource -> resource, SharedInformer.Settings.defaults());
        Controller<ResourceKey> controller = Controller.<ResourceKey>builder(NAME, key -> reconcile(api, informer, key))
                .workers(2)
                .leaderElection(api, Duration.ofSeconds(30))
                .build()
                .watch(informer, resource -> List.of(ResourceKey.of(resource)));
        controller.start();
        return () -> {
            controller.close();
            api.close();
        };
    }

    /**
     * The reconcile of one greeting: if it exists and lacks the label, set it. Reads the cache, so a deleted greeting is
     * simply done. Idempotent: a repeated run finds the label and writes nothing.
     */
    static Reconciler.Result reconcile(ApiClient api, SharedInformer<Resource> informer, ResourceKey key) {
        Resource greeting = informer.get(key.plan(), key.id()).orElse(null);
        if (greeting == null || (greeting.labels() != null && greeting.labels().containsKey(LABEL))) {
            return Reconciler.Result.done();
        }
        ObjectNode patch = Json.mapper().createObjectNode();
        patch.putObject("labels").put(LABEL, "true");
        api.patch(key.plan(), TYPE, key.id(), patch, null);
        return Reconciler.Result.done();
    }

    /** Registers the {@code greeting} type in the root plan, unless it exists already. */
    static void ensureType(ApiClient api) {
        ObjectNode type = Json.mapper().createObjectNode();
        type.put("id", TYPE);
        type.put("idStrategy", "name");
        type.put("scope", "plan");
        ObjectNode schema = type.putObject("schema");
        schema.put("type", "object");
        schema.putObject("properties").putObject("message").put("type", "string");
        try {
            api.create("root", "type", type);
        } catch (ApiException e) {
            if (e.status() != 409) {
                throw e;
            }
        }
    }

    private static String env(String name, String fallback) {
        String value = System.getenv(name);
        return value == null || value.isBlank() ? fallback : value;
    }
}
