package org.taskplan.server.api;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpResponse.BodyHandlers;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import org.taskplan.server.TestDataDir;
import org.taskplan.server.core.ResourceStore;
import org.taskplan.server.watch.WatchHub;
import tools.jackson.databind.JsonNode;

/** The watch endpoints over a real HTTP connection. The ring buffer is tiny, so older resumes read the event log. */
@SpringBootTest(
        webEnvironment = WebEnvironment.RANDOM_PORT,
        properties = {"taskplan.watch.ring-capacity=2", "taskplan.watch.heartbeat=200ms"})
@Timeout(30)
class WatchApiTest extends HttpApiTest {

    private static final String NDJSON = "application/x-ndjson";
    private static final String SSE = "text/event-stream";

    private final HttpClient client = HttpClient.newHttpClient();

    @Autowired
    ResourceStore store;

    @Autowired
    WatchHub hub;

    private String plan;

    @BeforeEach
    void setUp() throws IOException, InterruptedException {
        ensureType("{\"id\":\"w-item\",\"idStrategy\":\"name\",\"scope\":\"plan\",\"indexedFields\":[\"status\"]}");
        ensureType("{\"id\":\"w-other\",\"idStrategy\":\"name\",\"scope\":\"plan\"}");
        plan = "w" + UUID.randomUUID().toString().substring(0, 8);
        ensurePlan(plan);
    }

    /** An open stream; closing it disconnects. */
    private record Stream(HttpResponse<java.io.InputStream> response, BufferedReader lines) implements AutoCloseable {
        @Override
        public void close() throws IOException {
            lines.close();
        }

        String contentType() {
            return response.headers().firstValue("Content-Type").orElse("");
        }

        /** The next NDJSON event that is not a bookmark. */
        JsonNode change() throws IOException {
            while (true) {
                JsonNode event = JSON.readTree(lines.readLine());
                if (!event.get("event").stringValue().equals("BOOKMARK")) {
                    return event;
                }
            }
        }

        /** The lines of the next SSE frame, without the blank line. */
        List<String> frame() throws IOException {
            List<String> frame = new ArrayList<>();
            for (String line = lines.readLine(); !line.isEmpty(); line = lines.readLine()) {
                frame.add(line);
            }
            return frame;
        }

        /** The next SSE frame that carries a change. */
        List<String> changeFrame() throws IOException {
            while (true) {
                List<String> frame = frame();
                if (frame.size() == 3 && !frame.get(1).equals("event: BOOKMARK")) {
                    return frame;
                }
            }
        }
    }

    private Stream open(String path, String accept, String... headers) throws IOException, InterruptedException {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                .header("Authorization", "Bearer " + TestDataDir.ADMIN_TOKEN);
        if (accept != null) {
            request.header("Accept", accept);
        }
        if (headers.length > 0) {
            request.headers(headers);
        }
        HttpResponse<java.io.InputStream> response = client.send(request.build(), BodyHandlers.ofInputStream());
        assertThat(response.statusCode()).isEqualTo(200);
        return new Stream(response, new BufferedReader(new InputStreamReader(response.body(), StandardCharsets.UTF_8)));
    }

    private String items(String inPlan) {
        return "/api/v1/plans/" + inPlan + "/w-item";
    }

    private long create(String inPlan, String type, String id, String members)
            throws IOException, InterruptedException {
        HttpResponse<String> created = send(
                "POST",
                "/api/v1/plans/" + inPlan + "/" + type,
                JSON_TYPE,
                null,
                "{\"id\":\"" + id + "\"" + members + "}");
        assertThat(created.statusCode()).as(created.body()).isEqualTo(201);
        return JSON.readTree(created.body()).get("version").longValue();
    }

    private static String id(JsonNode event) {
        return event.get("object").get("id").stringValue();
    }

    @Test
    void ndjsonStreamsEveryKindOfChangeInOrder() throws Exception {
        try (Stream stream = open(items(plan) + "?watch=true", null)) {
            assertThat(stream.contentType()).startsWith(NDJSON);
            long added = create(plan, "w-item", plan + "-a", ",\"status\":\"open\"");
            HttpResponse<String> patched =
                    send("PATCH", items(plan) + "/" + plan + "-a", PATCH_TYPE, null, "{\"status\":\"done\"}");
            assertThat(patched.statusCode()).as(patched.body()).isEqualTo(200);
            long modified = JSON.readTree(patched.body()).get("version").longValue();
            send("DELETE", items(plan) + "/" + plan + "-a", null, null, null);

            JsonNode first = stream.change();
            assertThat(first.get("event").stringValue()).isEqualTo("ADDED");
            assertThat(first.get("version").longValue()).isEqualTo(added);
            assertThat(id(first)).isEqualTo(plan + "-a");
            JsonNode second = stream.change();
            assertThat(second.get("event").stringValue()).isEqualTo("MODIFIED");
            assertThat(second.get("object").get("status").stringValue()).isEqualTo("done");
            assertThat(second.get("version").longValue()).isEqualTo(modified).isGreaterThan(added);
            JsonNode third = stream.change();
            assertThat(third.get("event").stringValue()).isEqualTo("DELETED");
            // Revisions are store-wide and the built-in operators write too, so they are ordered but not consecutive.
            assertThat(third.get("version").longValue()).isGreaterThan(modified);
        }
    }

    @Test
    void sinceVersionOfAListResumesWithoutLossAndIdleStreamsGetBookmarks() throws Exception {
        create(plan, "w-item", plan + "-old", "");
        long listed = JSON.readTree(send("GET", items(plan), null, null, null).body())
                .get("version")
                .longValue();
        // More events than the ring buffer holds.
        long last = 0;
        for (int i = 0; i < 6; i++) {
            last = create(plan, "w-item", plan + "-" + i, "");
        }
        try (Stream stream = open(items(plan) + "?watch=true&sinceVersion=" + listed, NDJSON)) {
            assertThat(JSON.readTree(stream.lines().readLine()).toString())
                    .isEqualTo("{\"event\":\"BOOKMARK\",\"version\":" + listed + "}");
            for (int i = 0; i < 6; i++) {
                assertThat(id(stream.change())).isEqualTo(plan + "-" + i);
            }
            long unrelated = create(plan, "w-other", plan + "-x", "");
            assertThat(unrelated).isGreaterThan(last);
            JsonNode bookmark = JSON.readTree(stream.lines().readLine());
            while (bookmark.get("version").longValue() < unrelated) {
                bookmark = JSON.readTree(stream.lines().readLine());
            }
            assertThat(bookmark.get("event").stringValue()).isEqualTo("BOOKMARK");
        }
    }

    @Test
    void sseFramesCarryTheRevisionAndLastEventIdResumes() throws Exception {
        String url = items(plan) + "?watch=true&sinceVersion=" + store.currentRevision();
        long a = create(plan, "w-item", plan + "-a", "");
        long b = create(plan, "w-item", plan + "-b", "");
        try (Stream stream = open(url, SSE)) {
            assertThat(stream.contentType()).startsWith(SSE);
            List<String> frame = stream.changeFrame();
            assertThat(frame.get(0)).isEqualTo("id: " + a);
            assertThat(frame.get(1)).isEqualTo("event: ADDED");
            assertThat(frame.get(2)).startsWith("data: {\"event\":\"ADDED\",\"version\":" + a + ",");
        }
        // As EventSource does: same URL, plus the last id it saw.
        try (Stream stream = open(url, SSE, "Last-Event-ID", String.valueOf(a))) {
            assertThat(stream.changeFrame().get(0)).isEqualTo("id: " + b);
            List<String> frame = stream.frame();
            while (!frame.equals(List.of(": heartbeat"))) {
                frame = stream.frame();
            }
        }
    }

    @Test
    void selectorsAndPlanInheritanceFilterEvents() throws Exception {
        String child = plan + ".c";
        ensurePlan(child);
        String since = "&sinceVersion=" + store.currentRevision();
        create(plan, "w-item", plan + "-parent", ",\"status\":\"open\",\"labels\":{\"k\":\"v\"}");
        create(child, "w-item", plan + "-plain", ",\"status\":\"open\"");
        create(child, "w-item", plan + "-child", ",\"status\":\"done\",\"labels\":{\"k\":\"v\"}");

        try (Stream stream = open(items(child) + "?watch=true&labelSelector=k%3Dv" + since, null)) {
            assertThat(id(stream.change())).isEqualTo(plan + "-parent");
            assertThat(id(stream.change())).isEqualTo(plan + "-child");
        }
        try (Stream stream = open(items(child) + "?watch=true&inherit=false" + since, null)) {
            assertThat(id(stream.change())).isEqualTo(plan + "-plain");
        }
        try (Stream stream = open(items(child) + "?watch=true&fieldSelector=status%3Ddone" + since, null)) {
            assertThat(id(stream.change())).isEqualTo(plan + "-child");
        }
        try (Stream stream = open(items(plan) + "?watch=true&timeoutSeconds=1" + since, null)) {
            assertThat(id(stream.change())).isEqualTo(plan + "-parent");
            // Nothing of the sub-plan, and the stream ends at its timeout.
            String line;
            while ((line = stream.lines().readLine()) != null) {
                assertThat(line).contains("BOOKMARK");
            }
        }
    }

    @Test
    void labelSelectorTransitionReachesTheStreamAsDeleted() throws Exception {
        create(plan, "w-item", plan + "-t", ",\"labels\":{\"k\":\"v\"}");
        String since = "&sinceVersion=" + store.currentRevision();
        try (Stream stream = open(items(plan) + "?watch=true&labelSelector=k%3Dv" + since, null)) {
            send("PATCH", items(plan) + "/" + plan + "-t", PATCH_TYPE, null, "{\"labels\":{\"k\":\"w\"}}");
            JsonNode event = stream.change();
            assertThat(event.get("event").stringValue()).isEqualTo("DELETED");
            assertThat(id(event)).isEqualTo(plan + "-t");
            assertThat(event.get("object").get("labels").get("k").stringValue()).isEqualTo("w");
        }
    }

    @Test
    void fieldSelectorTransitionReachesTheStreamAsDeletedThenAdded() throws Exception {
        create(plan, "w-item", plan + "-f", ",\"status\":\"open\"");
        String since = "&sinceVersion=" + store.currentRevision();
        try (Stream stream = open(items(plan) + "?watch=true&fieldSelector=status%3Dopen" + since, null)) {
            send("PATCH", items(plan) + "/" + plan + "-f", PATCH_TYPE, null, "{\"status\":\"done\"}");
            JsonNode left = stream.change();
            assertThat(left.get("event").stringValue()).isEqualTo("DELETED");
            assertThat(left.get("object").get("status").stringValue()).isEqualTo("done");
            assertThat(left.has("previousFields")).isFalse();
            send("PATCH", items(plan) + "/" + plan + "-f", PATCH_TYPE, null, "{\"status\":\"open\"}");
            assertThat(stream.change().get("event").stringValue()).isEqualTo("ADDED");
        }
    }

    @Test
    void sendInitialEventsListsTheCurrentStateThenLiveEvents() throws Exception {
        create(plan, "w-item", plan + "-a", ",\"status\":\"open\"");
        create(plan, "w-item", plan + "-b", ",\"status\":\"done\"");
        long listed = store.currentRevision();
        try (Stream stream =
                open(items(plan) + "?watch=true&sendInitialEvents=true&fieldSelector=status%3Dopen", null)) {
            JsonNode initial = stream.change();
            assertThat(initial.get("event").stringValue()).isEqualTo("ADDED");
            assertThat(id(initial)).isEqualTo(plan + "-a");
            JsonNode bookmark = JSON.readTree(stream.lines().readLine());
            assertThat(bookmark.get("event").stringValue()).isEqualTo("BOOKMARK");
            // At least the revision before the watch: a built-in operator may have written in between.
            long from = bookmark.get("version").longValue();
            assertThat(from).isGreaterThanOrEqualTo(listed);

            long live = create(plan, "w-item", plan + "-c", ",\"status\":\"open\"");
            assertThat(live).isGreaterThan(from);
            JsonNode event = stream.change();
            assertThat(id(event)).isEqualTo(plan + "-c");
            assertThat(event.get("version").longValue()).isEqualTo(live);
        }
        assertThat(send("GET", items(plan) + "?watch=true&sendInitialEvents=true&sinceVersion=0", null, null, null)
                        .statusCode())
                .isEqualTo(400);
    }

    @Test
    void crossPlanWatchFollowsSeveralTypesInEveryPlan() throws Exception {
        long since = store.currentRevision();
        String other = plan + "x";
        try (Stream stream = open("/api/v1/watch?types=w-item,plan&sinceVersion=" + since, null)) {
            create(plan, "w-item", plan + "-a", "");
            create(plan, "w-other", plan + "-skipped", "");
            ensurePlan(other);
            create(other, "w-item", other + "-b", "");
            assertThat(id(stream.change())).isEqualTo(plan + "-a");
            assertThat(id(stream.change())).isEqualTo(other);
            assertThat(id(stream.change())).isEqualTo(other + "-b");
        }
    }

    @Test
    void aRevisionOutsideTheHistoryIsGoneBeforeStreaming() throws Exception {
        long old = store.currentRevision();
        for (int i = 0; i < 5; i++) {
            create(plan, "w-item", plan + "-" + i, "");
        }
        store.compact(old + 2);
        for (String accept : List.of(NDJSON, SSE)) {
            HttpResponse<String> gone = sendWithHeader(
                    "GET", items(plan) + "?watch=true&sinceVersion=" + old, null, "Accept", accept, null);
            assertThat(gone.statusCode()).isEqualTo(410);
            assertThat(gone.headers().firstValue("Content-Type").orElse("")).startsWith("application/problem+json");
            assertThat(problemCode(gone)).isEqualTo("compacted");
        }
        long future = store.currentRevision() + 1000;
        assertThat(send("GET", items(plan) + "?watch=true&sinceVersion=" + future, null, null, null)
                        .statusCode())
                .isEqualTo(410);
    }

    @Test
    void invalidRequestsAreProblems() throws Exception {
        assertThat(status(items(plan) + "?watch=true&sinceVersion=-1")).isEqualTo(400);
        assertThat(status(items(plan) + "?watch=true&sinceVersion=abc")).isEqualTo(400);
        assertThat(status(items(plan) + "?watch=true&timeoutSeconds=0")).isEqualTo(400);
        assertThat(status(items(plan) + "?watch=true&fieldSelector=nope%3D1")).isEqualTo(400);
        assertThat(status(items("missing") + "?watch=true")).isEqualTo(404);
        assertThat(status("/api/v1/plans/" + plan + "/nope?watch=true")).isEqualTo(404);
        assertThat(status("/api/v1/watch")).isEqualTo(400);
        assertThat(status("/api/v1/watch?types=nope")).isEqualTo(404);
        assertThat(sendWithHeader("GET", items(plan) + "?watch=true", null, "Last-Event-ID", "x", null)
                        .statusCode())
                .isEqualTo(400);
    }

    private int status(String path) throws IOException, InterruptedException {
        return send("GET", path, null, null, null).statusCode();
    }

    @Test
    void aDisconnectedClientIsUnsubscribed() throws Exception {
        // the built-in operators hold their own informer watches, so count against the subscribers before this client
        int before = hub.subscriberCount();
        try (Stream stream = open(items(plan) + "?watch=true", null)) {
            stream.lines().readLine();
            assertThat(hub.subscriberCount()).isGreaterThan(before);
        }
        long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        while (hub.subscriberCount() > before && System.nanoTime() < deadline) {
            Thread.sleep(50);
        }
        // the operators' informers may reconnect in between, so the count may sit below the baseline, not above it
        assertThat(hub.subscriberCount()).isLessThanOrEqualTo(before);
    }
}
