package org.taskplan.server.store.memory;

import java.time.Clock;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.function.Consumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.taskplan.server.core.ApiExceptions.GoneException;
import org.taskplan.server.core.AuditPage;
import org.taskplan.server.core.AuditQuery;
import org.taskplan.server.core.AuditRecord;
import org.taskplan.server.core.Event;
import org.taskplan.server.core.ListQuery;
import org.taskplan.server.core.ListResult;
import org.taskplan.server.core.Mutation;
import org.taskplan.server.core.Resource;
import org.taskplan.server.core.ResourceKey;
import org.taskplan.server.core.ResourceStore;
import org.taskplan.server.store.StoreSupport;

/**
 * Reference implementation of {@link ResourceStore}. All operations are serialized by one lock, so the revision order
 * is the commit order and concurrent writers never lose an update or reuse a revision. Listeners run under that lock.
 */
public final class InMemoryResourceStore implements ResourceStore {

    private static final Logger LOG = LoggerFactory.getLogger(InMemoryResourceStore.class);

    private final Clock clock;
    private final Object lock = new Object();
    private final TreeMap<ResourceKey, Resource> objects = new TreeMap<>(StoreSupport.ORDER);
    private final List<Event> log = new ArrayList<>();
    private final List<AuditRecord> audit = new ArrayList<>();
    private final List<Listener> listeners = new ArrayList<>();
    private final Map<String, Long> dayCounters = new HashMap<>();
    private long revision;
    private long compactedRevision;

    /** A registered watch listener. */
    private static final class Listener {
        final Consumer<Event> consumer;

        Listener(Consumer<Event> consumer) {
            this.consumer = consumer;
        }
    }

    public InMemoryResourceStore(Clock clock) {
        this.clock = clock;
    }

    @Override
    public Optional<Resource> get(ResourceKey key) {
        synchronized (lock) {
            return Optional.ofNullable(StoreSupport.live(objects, key, clock.instant()));
        }
    }

    @Override
    public List<Resource> expired() {
        synchronized (lock) {
            return StoreSupport.expired(objects, clock.instant());
        }
    }

    @Override
    public Optional<Resource> expiredUnder(ResourceKey key) {
        synchronized (lock) {
            return Optional.ofNullable(StoreSupport.expiredAt(objects, key, clock.instant()));
        }
    }

    @Override
    public ListResult list(ListQuery query) {
        synchronized (lock) {
            return StoreSupport.page(objects, query, clock.instant(), revision);
        }
    }

    @Override
    public List<Resource> commit(List<Mutation> mutations) {
        synchronized (lock) {
            StoreSupport.Plan plan = StoreSupport.plan(objects, mutations, revision, clock.instant());
            for (Map.Entry<ResourceKey, Resource> change : plan.changes().entrySet()) {
                if (change.getValue() == null) {
                    objects.remove(change.getKey());
                } else {
                    objects.put(change.getKey(), change.getValue());
                }
            }
            revision = plan.revision();
            audit.addAll(plan.audit());
            for (Event event : plan.events()) {
                log.add(event);
                publish(event);
            }
            return plan.results();
        }
    }

    @Override
    public List<Resource> commit(List<Mutation> mutations, Runnable guard) {
        synchronized (lock) {
            guard.run();
            return commit(mutations);
        }
    }

    @Override
    public long currentRevision() {
        synchronized (lock) {
            return revision;
        }
    }

    @Override
    public AuditPage audit(AuditQuery query) {
        synchronized (lock) {
            return StoreSupport.audit(audit, query);
        }
    }

    @Override
    public Subscription watch(long fromRevision, Consumer<Event> listener) {
        synchronized (lock) {
            if (fromRevision < compactedRevision) {
                throw new GoneException(
                        "revision " + fromRevision + " is compacted; oldest retained is " + compactedRevision);
            }
            for (Event event : log) {
                if (event.version() > fromRevision) {
                    listener.accept(event);
                }
            }
            Listener registered = new Listener(listener);
            listeners.add(registered);
            return () -> {
                synchronized (lock) {
                    listeners.remove(registered);
                }
            };
        }
    }

    @Override
    public void compact(long upToRevision) {
        synchronized (lock) {
            if (upToRevision > revision) {
                throw new IllegalArgumentException("cannot compact beyond current revision " + revision);
            }
            log.removeIf(event -> event.version() <= upToRevision);
            compactedRevision = Math.max(compactedRevision, upToRevision);
        }
    }

    @Override
    public String nextDayId(LocalDate day) {
        synchronized (lock) {
            String prefix = day.toString();
            long n = dayCounters.merge(prefix, 1L, Long::sum);
            return prefix + ":" + n;
        }
    }

    private void publish(Event event) {
        for (Listener listener : List.copyOf(listeners)) {
            try {
                listener.consumer.accept(event);
            } catch (RuntimeException e) {
                LOG.warn(
                        "watch listener failed on {} at revision {}; it still received the event",
                        event.key(),
                        event.version(),
                        e);
            }
        }
    }
}
