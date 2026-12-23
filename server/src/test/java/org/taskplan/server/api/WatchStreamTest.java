package org.taskplan.server.api;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.mock.web.MockHttpServletResponse;
import org.taskplan.server.core.Resource;
import org.taskplan.server.core.ResourceStore;
import org.taskplan.server.store.memory.InMemoryResourceStore;
import org.taskplan.server.watch.WatchFilter;
import org.taskplan.server.watch.WatchHub;
import org.taskplan.server.watch.WatchSubscription;
import tools.jackson.databind.json.JsonMapper;

/** How a stream ends when its subscription is closed under it. */
@Timeout(30)
class WatchStreamTest {

    private final ResourceStore store = new InMemoryResourceStore(Clock.systemUTC());

    private void create(int count) {
        for (int i = 0; i < count; i++) {
            Instant now = Instant.now();
            store.create(new Resource(
                    "task",
                    "p",
                    "t" + store.currentRevision(),
                    0,
                    now,
                    now,
                    "a",
                    "a",
                    Map.of(),
                    null,
                    JsonMapper.shared().createObjectNode()));
        }
    }

    private static String run(WatchHub hub, WatchSubscription subscription, WatchStream.Format format)
            throws Exception {
        MockHttpServletResponse response = new MockHttpServletResponse();
        new WatchStream(hub, Duration.ofSeconds(20))
                .run(subscription, 0, List.of(), format, Duration.ofMinutes(1), response);
        return response.getContentAsString();
    }

    @Test
    void aSlowConsumerWhosePositionWasCompactedGetsAnErrorEvent() throws Exception {
        try (WatchHub hub = new WatchHub(store, 1)) {
            WatchSubscription ndjson = hub.subscribe(0, WatchFilter.ofType("task"), 1);
            WatchSubscription sse = hub.subscribe(0, WatchFilter.ofType("task"), 1);
            create(5);
            store.compact(4);
            assertThat(run(hub, ndjson, WatchStream.Format.NDJSON)
                            .lines()
                            .toList()
                            .getLast())
                    .startsWith("{\"event\":\"ERROR\",\"error\":{\"code\":\"compacted\",\"status\":410,");
            assertThat(run(hub, sse, WatchStream.Format.SSE)).contains("\n\nevent: ERROR\ndata: {\"event\":\"ERROR\"");
        }
    }

    @Test
    void aSlowConsumerThatCanResumeJustEnds() throws Exception {
        try (WatchHub hub = new WatchHub(store, 1)) {
            WatchSubscription slow = hub.subscribe(0, WatchFilter.ofType("task"), 1);
            create(5);
            assertThat(run(hub, slow, WatchStream.Format.NDJSON)).isEqualTo("{\"event\":\"BOOKMARK\",\"version\":0}\n");
        }
    }

    @Test
    void closingTheHubEndsAnIdleStreamAtOnce() throws Exception {
        WatchHub hub = new WatchHub(store, 1);
        WatchSubscription idle = hub.subscribe(0, WatchFilter.ofType("task"), 1);
        Thread closer = Thread.startVirtualThread(() -> {
            try {
                Thread.sleep(200);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            hub.close();
        });
        long start = System.nanoTime();
        run(hub, idle, WatchStream.Format.NDJSON);
        closer.join();
        assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(10));
        assertThat(hub.subscribe(0, WatchFilter.ofType("task"), 1).isClosed()).isTrue();
    }

    @Test
    void acceptPicksTheFormat() {
        assertThat(WatchStream.Format.fromAccept("*/*")).isEqualTo(WatchStream.Format.NDJSON);
        assertThat(WatchStream.Format.fromAccept("application/json")).isEqualTo(WatchStream.Format.NDJSON);
        assertThat(WatchStream.Format.fromAccept("text/event-stream, */*")).isEqualTo(WatchStream.Format.SSE);
    }
}
