package org.taskplan.server.core;

import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.JsonNode;

/**
 * Deletes the blobs of deleted artifacts (PRD.md, Built-in type: artifact). A blob goes as soon as the delete of the last
 * artifact naming it is seen. A periodic {@link #sweep} removes what that misses: uploads that never became an artifact,
 * and deletions made while the server was down, once they are older than {@link #ORPHAN_AGE}.
 */
public final class BlobCollector implements AutoCloseable {

    /** How long an upload may stay without an artifact. */
    public static final Duration ORPHAN_AGE = Duration.ofHours(24);

    private static final Logger LOG = LoggerFactory.getLogger(BlobCollector.class);
    private static final String ARTIFACT = "artifact";
    private static final String CONTENT_REF = "contentRef";

    private final ResourceStore store;
    private final BlobStore blobs;
    private final Clock clock;
    private final ScheduledExecutorService executor = Executors.newSingleThreadScheduledExecutor(
            Thread.ofPlatform().name("artifact-blobs").daemon().factory());
    private ResourceStore.Subscription subscription;

    public BlobCollector(ResourceStore store, BlobStore blobs, Clock clock) {
        this.store = Objects.requireNonNull(store, "store");
        this.blobs = Objects.requireNonNull(blobs, "blobs");
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    /** Follows the store's deletions, and sweeps now and then every {@code period}. */
    public void start(Duration period) {
        if (!blobs.enabled()) {
            return;
        }
        subscription = store.watch(store.currentRevision(), this::onEvent);
        executor.scheduleWithFixedDelay(() -> guarded(this::sweep), 0, period.toMillis(), TimeUnit.MILLISECONDS);
    }

    private void onEvent(Event event) {
        if (event.type() != Event.EventType.DELETED
                || !ARTIFACT.equals(event.key().type())) {
            return;
        }
        String ref = refOf(event.object());
        if (ref != null) {
            executor.execute(() -> guarded(() -> {
                if (!referenced().contains(ref)) {
                    blobs.delete(ref);
                }
            }));
        }
    }

    /** Deletes the blobs older than {@link #ORPHAN_AGE} that no artifact names. */
    public void sweep() {
        // the candidates first: an artifact created after this seals its blob, which makes it recent again
        List<String> candidates = blobs.modifiedBefore(clock.instant().minus(ORPHAN_AGE));
        if (candidates.isEmpty()) {
            return;
        }
        Set<String> referenced = referenced();
        candidates.stream().filter(ref -> !referenced.contains(ref)).forEach(blobs::delete);
    }

    private Set<String> referenced() {
        return store.list(ListQuery.all(ARTIFACT)).items().stream()
                .map(BlobCollector::refOf)
                .filter(Objects::nonNull)
                .collect(Collectors.toSet());
    }

    private static String refOf(Resource artifact) {
        if (artifact == null) {
            return null;
        }
        JsonNode ref = artifact.body().get(CONTENT_REF);
        return ref != null && ref.isString() ? ref.stringValue() : null;
    }

    private static void guarded(Runnable task) {
        try {
            task.run();
        } catch (RuntimeException e) {
            LOG.warn("artifact blob collection failed", e);
        }
    }

    @Override
    public void close() {
        if (subscription != null) {
            subscription.close();
        }
        executor.shutdownNow();
    }
}
