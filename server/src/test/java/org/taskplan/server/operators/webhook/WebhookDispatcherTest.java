package org.taskplan.server.operators.webhook;

import static org.assertj.core.api.Assertions.assertThat;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.taskplan.server.core.Event;
import org.taskplan.server.core.Event.EventType;
import org.taskplan.server.core.ListResult;
import org.taskplan.server.core.Resource;
import org.taskplan.server.core.ResourceKey;
import org.taskplan.server.core.TypeCatalog;
import org.taskplan.server.operators.client.ApiClient;
import org.taskplan.server.watch.WatchItem;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

class WebhookDispatcherTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final Instant START = Instant.parse("2026-12-22T10:00:00Z");
    private static final String SECRET = "0123456789abcdef";
    private static final String SUBSCRIPTION = "hooks";

    private MutableClock clock;
    private FakeApi api;
    private Receiver receiver;

    @BeforeEach
    void setUp() throws IOException {
        clock = new MutableClock(START);
        api = new FakeApi();
        receiver = new Receiver();
    }

    @AfterEach
    void tearDown() {
        receiver.close();
    }

    @Test
    void delivers_matching_changes_signed_in_version_order() throws Exception {
        subscribe(List.of("task"));
        WebhookDispatcher dispatcher = dispatcher();
        dispatcher.runCycle(); // the cursor starts at the subscription's own version

        api.put("task", "t1", "a");
        api.put("comment", "c1", "not delivered: another type");
        api.put("task", "t2", "b");
        int delivered = dispatcher.runCycle();

        assertThat(delivered).isEqualTo(2);
        assertThat(receiver.accepted()).hasSize(2);
        Attempt first = receiver.accepted().get(0);
        Attempt second = receiver.accepted().get(1);
        assertThat(first.event()).isEqualTo("ADDED");
        assertThat(first.keyId()).isEqualTo("t1");
        assertThat(second.keyId()).isEqualTo("t2");
        assertThat(first.version()).isLessThan(second.version());
        assertThat(first.signature()).isEqualTo("sha256=" + WebhookSender.sign(SECRET, first.body()));
        assertThat(first.delivery()).isNotBlank();
        // the cursor moved past the last delivery (status writes take revisions too), and never back
        assertThat(api.statusOf(SUBSCRIPTION).path("revision").asLong()).isGreaterThanOrEqualTo(second.version());
    }

    @Test
    void receiver_down_then_up_gets_the_backlog_in_order() throws Exception {
        subscribe(List.of("task"));
        WebhookDispatcher dispatcher = dispatcher();
        dispatcher.runCycle();

        receiver.status.set(503);
        api.put("task", "t1", "a");
        api.put("task", "t2", "b");
        api.put("task", "t3", "c");

        assertThat(dispatcher.runCycle()).isZero();
        assertThat(api.statusOf(SUBSCRIPTION).path("consecutiveFailures").asInt())
                .isEqualTo(1);

        // within the backoff window nothing is attempted
        clock.advance(Duration.ofMillis(500));
        dispatcher.runCycle();
        assertThat(receiver.attempts()).hasSize(1);

        clock.advance(Duration.ofSeconds(1));
        dispatcher.runCycle();
        clock.advance(Duration.ofSeconds(2));
        dispatcher.runCycle();
        assertThat(receiver.attempts()).hasSize(3);

        receiver.status.set(200);
        clock.advance(Duration.ofSeconds(4));
        assertThat(dispatcher.runCycle()).isEqualTo(3);

        assertThat(receiver.accepted()).extracting(Attempt::keyId).containsExactly("t1", "t2", "t3");
        // the retries of the first change carry the same delivery id
        List<String> firstDeliveries = receiver.attempts().stream()
                .filter(a -> "t1".equals(a.keyId()))
                .map(Attempt::delivery)
                .distinct()
                .toList();
        assertThat(firstDeliveries).hasSize(1);
        assertThat(api.statusOf(SUBSCRIPTION).path("consecutiveFailures").asInt())
                .isZero();
    }

    @Test
    void cursor_survives_a_restart() throws Exception {
        subscribe(List.of("task"));
        WebhookDispatcher before = dispatcher();
        before.runCycle();
        api.put("task", "t1", "a");
        assertThat(before.runCycle()).isEqualTo(1);
        before.close();

        api.put("task", "t2", "b");
        api.put("task", "t3", "c");
        WebhookDispatcher after = dispatcher();
        assertThat(after.runCycle()).isEqualTo(2);

        assertThat(receiver.accepted()).extracting(Attempt::keyId).containsExactly("t1", "t2", "t3");
        after.close();
    }

    @Test
    void subscription_is_disabled_after_max_consecutive_failures() throws Exception {
        subscribe(List.of("task"));
        WebhookDispatcher dispatcher = dispatcher();
        dispatcher.runCycle();

        receiver.status.set(500);
        api.put("task", "t1", "a");
        for (int i = 0; i < WebhookDispatcher.MAX_FAILURES; i++) {
            dispatcher.runCycle();
            clock.advance(Duration.ofHours(2));
        }

        assertThat(receiver.attempts()).hasSize(WebhookDispatcher.MAX_FAILURES);
        assertThat(api.bodyOf(SUBSCRIPTION).path("active").asBoolean()).isFalse();
        // inactive subscriptions are not attempted any more
        dispatcher.runCycle();
        assertThat(receiver.attempts()).hasSize(WebhookDispatcher.MAX_FAILURES);
        dispatcher.close();
    }

    @Test
    void backoff_doubles_from_one_second_up_to_one_hour() {
        assertThat(WebhookDispatcher.backoff(1)).isEqualTo(Duration.ofSeconds(1));
        assertThat(WebhookDispatcher.backoff(2)).isEqualTo(Duration.ofSeconds(2));
        assertThat(WebhookDispatcher.backoff(4)).isEqualTo(Duration.ofSeconds(8));
        assertThat(WebhookDispatcher.backoff(20)).isEqualTo(Duration.ofHours(1));
    }

    @Test
    void secret_is_hidden_in_the_response_form() {
        ObjectNode body = JSON.createObjectNode();
        body.put("url", "http://example.invalid/hook");
        body.put("secret", SECRET);
        Resource stored = new Resource(
                WebhookSubscriptions.TYPE, TypeCatalog.ROOT_PLAN, "s", 3, START, START, "u", "u", Map.of(), null, body);

        Resource shown = WebhookSubscriptions.redact(stored);

        assertThat(shown.body().has("secret")).isFalse();
        assertThat(shown.body().path("secretSet").asBoolean()).isTrue();
        assertThat(stored.body().path("secret").asString()).isEqualTo(SECRET);
    }

    private void subscribe(List<String> types) {
        ObjectNode body = JSON.createObjectNode();
        body.put("url", receiver.url());
        body.put("secret", SECRET);
        body.set("types", JSON.valueToTree(types));
        api.put(WebhookSubscriptions.TYPE, SUBSCRIPTION, body);
    }

    private WebhookDispatcher dispatcher() {
        return new WebhookDispatcher(api, clock, null, Duration.ofSeconds(1), WebhookDispatcher.defaultHttpClient());
    }

    /** One request the receiver got. */
    private record Attempt(
            String event, String delivery, String signature, byte[] body, int status, String keyId, long version) {}

    /** A local HTTP receiver that answers with {@code status}, and records every request. */
    private static final class Receiver {
        final AtomicInteger status = new AtomicInteger(200);
        final List<Attempt> attempts = new CopyOnWriteArrayList<>();
        final HttpServer server;

        Receiver() throws IOException {
            server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
            server.createContext("/hook", exchange -> {
                byte[] body = exchange.getRequestBody().readAllBytes();
                int answer = status.get();
                JsonNode node = JSON.readTree(body);
                attempts.add(new Attempt(
                        exchange.getRequestHeaders().getFirst(WebhookSender.EVENT_HEADER),
                        exchange.getRequestHeaders().getFirst(WebhookSender.DELIVERY_HEADER),
                        exchange.getRequestHeaders().getFirst(WebhookSender.SIGNATURE_HEADER),
                        body,
                        answer,
                        node.path("key").path("id").asString(),
                        node.path("version").asLong()));
                exchange.sendResponseHeaders(answer, -1);
                exchange.close();
            });
            server.start();
        }

        String url() {
            return "http://localhost:" + server.getAddress().getPort() + "/hook";
        }

        List<Attempt> attempts() {
            return attempts;
        }

        List<Attempt> accepted() {
            return attempts.stream().filter(a -> a.status() / 100 == 2).toList();
        }

        void close() {
            server.stop(0);
        }
    }

    /** A clock the test moves by hand. */
    private static final class MutableClock extends Clock {
        private Instant now;

        MutableClock(Instant now) {
            this.now = now;
        }

        void advance(Duration by) {
            now = now.plus(by);
        }

        @Override
        public ZoneId getZone() {
            return ZoneId.of("UTC");
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }

    /** An in-memory store with the write semantics the dispatcher relies on: an event log, merge-patch, and watches from a version. */
    static final class FakeApi implements ApiClient {
        private final Map<String, Resource> store = new HashMap<>();
        private final List<Event> events = new ArrayList<>();
        private long revision = 1;

        /** Stores a resource with a {@code title}, as a test change. */
        Resource put(String type, String id, String title) {
            ObjectNode body = JSON.createObjectNode();
            body.put("title", title);
            return put(type, id, body);
        }

        @Override
        public Resource create(String plan, String type, ObjectNode body) {
            throw new UnsupportedOperationException("use put(type, id, title) in tests");
        }

        synchronized Resource put(String type, String id, ObjectNode body) {
            long version = revision++;
            Resource resource = new Resource(
                    type, TypeCatalog.ROOT_PLAN, id, version, START, START, "u", "u", Map.of(), null, body.deepCopy());
            store.put(type + "/" + id, resource);
            events.add(new Event(EventType.ADDED, ResourceKey.of(resource), version, resource));
            return resource;
        }

        synchronized JsonNode statusOf(String id) {
            return store.get(WebhookSubscriptions.TYPE + "/" + id).body().path("status");
        }

        synchronized JsonNode bodyOf(String id) {
            return store.get(WebhookSubscriptions.TYPE + "/" + id).body();
        }

        @Override
        public synchronized Resource get(ResourceKey key) {
            return store.get(key.type() + "/" + key.id());
        }

        @Override
        public synchronized ListResult list(ListOptions options) {
            List<Resource> items = new ArrayList<>();
            for (Resource r : store.values()) {
                if (r.type().equals(options.type())) {
                    items.add(r);
                }
            }
            return new ListResult(items, revision - 1, null);
        }

        @Override
        public synchronized Resource patch(ResourceKey key, ObjectNode patch, Long expectedVersion) {
            Resource current = get(key);
            ObjectNode body = current.body().deepCopy();
            merge(body, patch);
            long version = revision++;
            Resource updated = new Resource(
                    current.type(),
                    current.plan(),
                    current.id(),
                    version,
                    current.createdTime(),
                    current.updatedTime(),
                    current.createdBy(),
                    current.updatedBy(),
                    current.labels(),
                    current.expireTime(),
                    body);
            store.put(key.type() + "/" + key.id(), updated);
            events.add(new Event(EventType.MODIFIED, key, version, updated));
            return updated;
        }

        private static void merge(ObjectNode target, ObjectNode patch) {
            patch.properties().forEach(entry -> {
                JsonNode value = entry.getValue();
                if (value.isObject() && target.get(entry.getKey()) instanceof ObjectNode existing) {
                    merge(existing, (ObjectNode) value);
                } else if (value.isNull()) {
                    target.remove(entry.getKey());
                } else {
                    target.set(entry.getKey(), value.deepCopy());
                }
            });
        }

        @Override
        public Resource delete(ResourceKey key, Long expectedVersion) {
            throw new UnsupportedOperationException();
        }

        @Override
        public ApiWatch watch(WatchOptions options) {
            List<Event> pending;
            synchronized (this) {
                pending = events.stream()
                        .filter(e -> e.version() > options.sinceVersion())
                        .filter(e -> e.key().type().equals(options.type()))
                        .toList();
            }
            return new ApiWatch() {
                private int next;

                @Override
                public WatchItem next(Duration idle) {
                    if (next < pending.size()) {
                        return new WatchItem.Change(pending.get(next++));
                    }
                    synchronized (FakeApi.this) {
                        return new WatchItem.Bookmark(revision - 1);
                    }
                }

                @Override
                public void close() {}
            };
        }
    }
}
