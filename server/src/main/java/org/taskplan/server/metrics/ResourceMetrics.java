package org.taskplan.server.metrics;

import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import org.taskplan.server.core.Event;
import org.taskplan.server.core.Resource;
import org.taskplan.server.core.ResourceKey;
import tools.jackson.databind.JsonNode;

/**
 * Turns the store's change events into the resource meters of {@link TaskplanMetrics}: the revision rate, the scheduling
 * latency and run outcomes of taskruns, and the workspace phases per pool. Each event is handled once, in revision order,
 * on the thread that committed the write, so the work stays small.
 *
 * <p>A taskrun phase is counted once per transition: repeated writes that keep a phase do not count again. The record of
 * transitions is bounded; after a restart it starts empty, and the store does not replay history to this listener.
 */
public final class ResourceMetrics implements Consumer<Event> {

    /** Taskrun phases after which a run is finished. */
    static final Set<String> TERMINAL_RUN_PHASES = Set.of("succeeded", "failed", "canceled");

    /** The most recent transitions remembered, so a repeated write is not counted twice. */
    static final int TRANSITION_MEMORY = 10_000;

    private static final String TASKRUN = "taskrun";
    private static final String WORKSPACE = "workspace";
    private static final String POOL_LABEL = "pool";

    private final TaskplanMetrics metrics;
    private final Map<String, Workspace> workspaces = new HashMap<>();
    private final Set<String> transitions = Collections.newSetFromMap(new LinkedHashMap<>() {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, Boolean> eldest) {
            return size() > TRANSITION_MEMORY;
        }
    });

    /** Where a workspace was last counted: its pool and phase. */
    private record Workspace(String pool, String phase) {}

    public ResourceMetrics(TaskplanMetrics metrics) {
        this.metrics = metrics;
    }

    @Override
    public synchronized void accept(Event event) {
        ResourceKey key = event.key();
        metrics.revision(key.type());
        if (event.object() == null) {
            return;
        }
        if (TASKRUN.equals(key.type())) {
            taskrun(event, key);
        } else if (WORKSPACE.equals(key.type())) {
            workspace(event, key);
        }
    }

    /**
     * Counts the workspaces again from {@code current}, all the stored ones, after lost events. Run transitions that were
     * lost stay uncounted.
     */
    public synchronized void recountWorkspaces(List<Resource> current) {
        workspaces
                .values()
                .forEach(w -> metrics.workspaceCount(w.pool(), w.phase()).decrementAndGet());
        workspaces.clear();
        current.forEach(resource -> count(ResourceKey.of(resource), resource));
    }

    private void taskrun(Event event, ResourceKey key) {
        if (event.type() == Event.EventType.DELETED) {
            return;
        }
        Resource run = event.object();
        JsonNode body = run.body();
        String phase = text(body.path("phase"));
        if (phase == null || !transitions.add(key + "#" + phase)) {
            return;
        }
        Instant started = instant(body.path("startTime"));
        if ("running".equals(phase)) {
            if (started != null && run.createdTime() != null) {
                metrics.schedulingLatency(Duration.between(run.createdTime(), started));
            }
        } else if (TERMINAL_RUN_PHASES.contains(phase)) {
            Instant ended = instant(body.path("endTime"));
            Duration duration = started != null && ended != null ? Duration.between(started, ended) : null;
            metrics.runFinished(phase, duration);
        }
    }

    private void workspace(Event event, ResourceKey key) {
        Workspace previous = workspaces.remove(key.toString());
        if (previous != null) {
            metrics.workspaceCount(previous.pool(), previous.phase()).decrementAndGet();
        }
        if (event.type() != Event.EventType.DELETED) {
            count(key, event.object());
        }
    }

    private void count(ResourceKey key, Resource workspace) {
        String phase = text(workspace.body().path("phase"));
        if (phase == null) {
            return;
        }
        String pool = workspace.labels() == null ? null : workspace.labels().get(POOL_LABEL);
        Workspace current = new Workspace(pool == null ? "none" : pool, phase);
        workspaces.put(key.toString(), current);
        AtomicInteger count = metrics.workspaceCount(current.pool(), current.phase());
        count.incrementAndGet();
    }

    private static String text(JsonNode node) {
        return node == null || node.isMissingNode() || node.isNull() ? null : node.asString();
    }

    /** The instant of an RFC 3339 date-time (with any offset), or null when absent or malformed. */
    private static Instant instant(JsonNode node) {
        String text = text(node);
        if (text == null) {
            return null;
        }
        try {
            return OffsetDateTime.parse(text).toInstant();
        } catch (DateTimeParseException malformed) {
            return null;
        }
    }
}
