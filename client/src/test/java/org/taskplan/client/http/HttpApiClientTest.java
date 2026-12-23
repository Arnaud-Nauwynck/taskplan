package org.taskplan.client.http;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sun.net.httpserver.HttpServer;
import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.taskplan.client.api.ApiClient.ApiWatch;
import org.taskplan.client.api.ApiClient.ListOptions;
import org.taskplan.client.api.ApiClient.Propagation;
import org.taskplan.client.api.ApiClient.WatchOptions;
import org.taskplan.client.api.ApiException;
import org.taskplan.client.api.GoneException;
import org.taskplan.client.api.ListPage;
import org.taskplan.client.api.WatchItem;
import org.taskplan.client.model.OwnerReference;
import org.taskplan.client.model.Resource;
import org.taskplan.client.testsupport.FakeTaskplanServer;

class HttpApiClientTest {

    private FakeTaskplanServer server;
    private HttpApiClient client;

    @BeforeEach
    void setUp() throws Exception {
        server = new FakeTaskplanServer();
        client = HttpApiClient.builder(server.url()).build();
    }

    @AfterEach
    void tearDown() {
        client.close();
        server.close();
    }

    @Test
    void getAndListReturnTheResourcesAndTheListVersion() {
        server.put("root", "task", "t1", "first");
        server.put("root", "task", "t2", "second");

        ListPage page = client.list(ListOptions.of("root", "task"));

        assertThat(page.items()).extracting(r -> r.id()).containsExactly("t1", "t2");
        assertThat(page.version()).isEqualTo(server.version());
        assertThat(page.continueToken()).isNull();
        assertThat(client.get("root", "task", "t1").additionalProperties()).containsEntry("title", "first");
    }

    @Test
    void getOfAnAbsentResourceIsA404() {
        assertThatThrownBy(() -> client.get("root", "task", "nope"))
                .isInstanceOfSatisfying(
                        ApiException.class, e -> assertThat(e.status()).isEqualTo(404));
    }

    @Test
    void deleteSendsThePropagationAndReadsTheGarbageCollectionFields() throws Exception {
        List<String> queries = new CopyOnWriteArrayList<>();
        byte[] body = ("{\"type\":\"task\",\"plan\":\"root\",\"id\":\"t1\",\"version\":2,"
                        + "\"ownerReferences\":[{\"type\":\"task\",\"id\":\"t0\"}],"
                        + "\"finalizers\":[\"example/cleanup\"],\"deletionTime\":\"2026-12-22T10:00:00Z\"}")
                .getBytes(StandardCharsets.UTF_8);
        HttpServer stub = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        stub.createContext("/", exchange -> {
            queries.add(String.valueOf(exchange.getRequestURI().getRawQuery()));
            exchange.sendResponseHeaders(202, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        stub.start();
        try (HttpApiClient deleting = HttpApiClient.builder(
                        "http://127.0.0.1:" + stub.getAddress().getPort())
                .build()) {
            Resource accepted = deleting.delete("root", "task", "t1", null, Propagation.ORPHAN);
            deleting.delete("root", "task", "t1", null);

            assertThat(queries).containsExactly("propagation=orphan", "null");
            assertThat(accepted.ownerReferences()).containsExactly(new OwnerReference("task", "t0"));
            assertThat(accepted.finalizers()).containsExactly("example/cleanup");
            assertThat(accepted.deletionTime()).isEqualTo(Instant.parse("2026-12-22T10:00:00Z"));
            assertThat(accepted.additionalProperties()).isEmpty();
        } finally {
            stub.stop(0);
        }
    }

    @Test
    void aWatchFromACompactedVersionIsGone() {
        server.put("root", "task", "t1", "first");
        server.compact();

        assertThatThrownBy(() -> client.watch(WatchOptions.of("root", "task", 0)))
                .isInstanceOf(GoneException.class)
                .satisfies(e -> assertThat(((ApiException) e).status()).isEqualTo(410));
    }

    @Test
    void aWatchDeliversChangesAndBookmarksThenEndsWhenDropped() throws InterruptedException {
        long start = server.version();
        ApiWatch watch = client.watch(WatchOptions.of("root", "task", start));
        try {
            assertThat(watch.next(Duration.ofSeconds(5))).isEqualTo(new WatchItem.Bookmark(start));

            server.put("root", "task", "t1", "first");
            WatchItem change = watch.next(Duration.ofSeconds(5));
            assertThat(change).isInstanceOf(WatchItem.Change.class);
            assertThat(((WatchItem.Change) change).type()).isEqualTo("ADDED");
            assertThat(((WatchItem.Change) change).object().id()).isEqualTo("t1");
            assertThat(((WatchItem.Change) change).version()).isEqualTo(server.version());

            assertThat(watch.next(Duration.ofMillis(50))).isInstanceOf(WatchItem.Bookmark.class);
            server.dropWatches();
            WatchItem closed = watch.next(Duration.ofSeconds(5));
            assertThat(closed).isInstanceOf(WatchItem.Closed.class);
        } finally {
            watch.close();
        }
    }

    @Test
    void anIdleWatchReturnsIdleAndStillOpen() throws InterruptedException {
        ApiWatch watch = client.watch(WatchOptions.of("root", "task", server.version()));
        try {
            watch.next(Duration.ofSeconds(5)); // the starting bookmark
            assertThat(watch.next(Duration.ofMillis(20))).isInstanceOf(WatchItem.Idle.class);
        } finally {
            watch.close();
        }
        long deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
        while (server.openWatches() != 0 && System.nanoTime() < deadline) {
            Thread.sleep(5);
        }
        assertThat(server.openWatches()).isZero();
    }

    @Test
    void aGoneEventInTheStreamIsRaisedByNext() throws Exception {
        ApiWatch watch = HttpApiWatch.start(stream("{\"event\":\"BOOKMARK\",\"version\":3}\n"
                + "{\"event\":\"ERROR\",\"error\":{\"code\":\"gone\",\"status\":410,\"title\":\"Gone\"}}\n"));
        try {
            assertThat(watch.next(Duration.ofSeconds(5))).isEqualTo(new WatchItem.Bookmark(3));
            assertThatThrownBy(() -> watch.next(Duration.ofSeconds(5))).isInstanceOf(GoneException.class);
        } finally {
            watch.close();
        }
    }

    @Test
    void anErrorEventOtherThanGoneIsAnApiException() throws Exception {
        ApiWatch watch = HttpApiWatch.start(stream(
                "{\"event\":\"ERROR\",\"error\":{\"code\":\"forbidden\",\"status\":403,\"title\":\"Forbidden\"}}\n"));
        try {
            assertThatThrownBy(() -> watch.next(Duration.ofSeconds(5)))
                    .isInstanceOfSatisfying(
                            ApiException.class, e -> assertThat(e.status()).isEqualTo(403));
        } finally {
            watch.close();
        }
    }

    private static InputStream stream(String text) {
        return new ByteArrayInputStream(text.getBytes(StandardCharsets.UTF_8));
    }
}
