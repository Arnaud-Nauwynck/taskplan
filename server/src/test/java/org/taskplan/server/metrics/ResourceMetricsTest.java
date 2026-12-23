package org.taskplan.server.metrics;

import static org.assertj.core.api.Assertions.assertThat;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Instant;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.taskplan.server.core.Event;
import org.taskplan.server.core.Resource;
import org.taskplan.server.core.ResourceKey;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

class ResourceMetricsTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final Instant CREATED = Instant.parse("2026-12-22T10:00:00Z");

    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
    private final ResourceMetrics metrics = new ResourceMetrics(new TaskplanMetrics(registry));

    @Test
    void taskrunTransitionsAreCountedOnce() {
        ResourceKey key = new ResourceKey("taskrun", "proj", "r1");
        metrics.accept(
                event(Event.EventType.ADDED, key, "{\"phase\":\"running\",\"startTime\":\"2026-12-22T10:00:05Z\"}"));
        // a repeated write that keeps the phase is not a new transition
        metrics.accept(
                event(Event.EventType.MODIFIED, key, "{\"phase\":\"running\",\"startTime\":\"2026-12-22T10:00:05Z\"}"));
        assertThat(timer(TaskplanMetrics.SCHEDULING_LATENCY).count()).isEqualTo(1);
        assertThat(timer(TaskplanMetrics.SCHEDULING_LATENCY).totalTime(java.util.concurrent.TimeUnit.SECONDS))
                .isEqualTo(5.0);

        metrics.accept(
                event(
                        Event.EventType.MODIFIED,
                        key,
                        "{\"phase\":\"succeeded\",\"startTime\":\"2026-12-22T10:00:05Z\",\"endTime\":\"2026-12-22T10:00:35+00:00\"}"));
        metrics.accept(
                event(
                        Event.EventType.MODIFIED,
                        key,
                        "{\"phase\":\"succeeded\",\"startTime\":\"2026-12-22T10:00:05Z\",\"endTime\":\"2026-12-22T10:00:35Z\"}"));
        assertThat(registry.counter(TaskplanMetrics.TASKRUN_OUTCOMES, "phase", "succeeded")
                        .count())
                .isEqualTo(1);
        assertThat(timer(TaskplanMetrics.TASKRUN_DURATION, "phase", "succeeded")
                        .totalTime(java.util.concurrent.TimeUnit.SECONDS))
                .isEqualTo(30.0);
    }

    @Test
    void workspacePhasesFollowTheirPool() {
        ResourceKey key = new ResourceKey("workspace", "proj", "w1");
        metrics.accept(event(Event.EventType.ADDED, key, "{\"phase\":\"idle\"}", Map.of("pool", "p1")));
        assertThat(gauge("idle", "p1")).isEqualTo(1);

        metrics.accept(event(Event.EventType.MODIFIED, key, "{\"phase\":\"busy\"}", Map.of("pool", "p1")));
        assertThat(gauge("idle", "p1")).isZero();
        assertThat(gauge("busy", "p1")).isEqualTo(1);

        metrics.accept(event(Event.EventType.DELETED, key, "{\"phase\":\"busy\"}", Map.of("pool", "p1")));
        assertThat(gauge("busy", "p1")).isZero();
    }

    private Timer timer(String name, String... tags) {
        return registry.timer(name, tags);
    }

    private double gauge(String phase, String pool) {
        Gauge found = registry.get(TaskplanMetrics.WORKSPACES)
                .tags("pool", pool, "phase", phase)
                .gauge();
        return found.value();
    }

    private static Event event(Event.EventType type, ResourceKey key, String body) {
        return event(type, key, body, Map.of());
    }

    private static Event event(Event.EventType type, ResourceKey key, String body, Map<String, String> labels) {
        Resource resource = new Resource(
                key.type(),
                key.plan(),
                key.id(),
                1,
                CREATED,
                CREATED,
                "user:a",
                "user:a",
                labels,
                null,
                (ObjectNode) JSON.readTree(body),
                null,
                null,
                null);
        return new Event(type, key, 1, resource);
    }
}
