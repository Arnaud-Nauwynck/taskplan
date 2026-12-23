package org.taskplan.server.store.memory;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.function.Consumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.taskplan.server.core.ApiExceptions.AlreadyExistsException;
import org.taskplan.server.core.ApiExceptions.GoneException;
import org.taskplan.server.core.ApiExceptions.InvalidException;
import org.taskplan.server.core.ApiExceptions.NotFoundException;
import org.taskplan.server.core.ApiExceptions.VersionConflictException;
import org.taskplan.server.core.ErrorCode;
import org.taskplan.server.core.Event;
import org.taskplan.server.core.Event.EventType;
import org.taskplan.server.core.ListQuery;
import org.taskplan.server.core.ListResult;
import org.taskplan.server.core.Mutation;
import org.taskplan.server.core.Resource;
import org.taskplan.server.core.ResourceKey;
import org.taskplan.server.core.ResourceStore;
import tools.jackson.databind.JsonNode;

/**
 * Reference implementation of {@link ResourceStore}. All operations are serialized by one lock, so the revision order
 * is the commit order and concurrent writers never lose an update or reuse a revision. Listeners run under that lock.
 */
public final class InMemoryResourceStore implements ResourceStore {

    private static final Logger LOG = LoggerFactory.getLogger(InMemoryResourceStore.class);

    /** Storage order: type, then plan, then id. Lists within one type are therefore ordered by (plan, id). */
    private static final Comparator<ResourceKey> ORDER = Comparator.comparing(ResourceKey::type)
            .thenComparing(ResourceKey::plan)
            .thenComparing(ResourceKey::id);

    private final Clock clock;
    private final Object lock = new Object();
    private final TreeMap<ResourceKey, Resource> objects = new TreeMap<>(ORDER);
    private final List<Event> log = new ArrayList<>();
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

    /** The planned effect of one mutation, applied only after the whole batch validated. */
    private record Planned(EventType type, ResourceKey key, Resource after, Resource object, long version) {}

    public InMemoryResourceStore(Clock clock) {
        this.clock = clock;
    }

    @Override
    public Optional<Resource> get(ResourceKey key) {
        synchronized (lock) {
            return Optional.ofNullable(live(objects, key, clock.instant()));
        }
    }

    @Override
    public ListResult list(ListQuery query) {
        synchronized (lock) {
            Instant now = clock.instant();
            ResourceKey after = decodeContinue(query);
            List<Resource> items = new ArrayList<>();
            String next = null;
            for (Map.Entry<ResourceKey, Resource> entry : objects.entrySet()) {
                ResourceKey key = entry.getKey();
                if (!key.type().equals(query.type())) {
                    continue;
                }
                if (after != null && ORDER.compare(key, after) <= 0) {
                    continue;
                }
                Resource resource = entry.getValue();
                if (resource.isExpired(now) || !matches(query, key, resource)) {
                    continue;
                }
                if (query.limit() > 0 && items.size() == query.limit()) {
                    next = encodeContinue(ResourceKey.of(items.getLast()));
                    break;
                }
                items.add(resource);
            }
            return new ListResult(items, revision, next);
        }
    }

    @Override
    public List<Resource> commit(List<Mutation> mutations) {
        synchronized (lock) {
            Instant now = clock.instant();
            Map<ResourceKey, Resource> overlay = new HashMap<>();
            List<Planned> planned = new ArrayList<>();
            List<Resource> results = new ArrayList<>();
            long next = revision;
            for (Mutation mutation : mutations) {
                next++;
                switch (mutation) {
                    case Mutation.Create create -> {
                        ResourceKey key = ResourceKey.of(create.resource());
                        if (current(overlay, key, now) != null) {
                            throw new AlreadyExistsException("resource already exists: " + key, key.toString());
                        }
                        Resource stored = create.resource().withVersion(next);
                        overlay.put(key, stored);
                        planned.add(new Planned(EventType.ADDED, key, stored, stored, next));
                        results.add(stored);
                    }
                    case Mutation.Update update -> {
                        ResourceKey key = ResourceKey.of(update.resource());
                        Resource before = requireCurrent(overlay, key, now);
                        checkVersion(before, update.expectedVersion(), key);
                        Resource stored = update.resource().withVersion(next);
                        overlay.put(key, stored);
                        planned.add(new Planned(EventType.MODIFIED, key, stored, stored, next));
                        results.add(stored);
                    }
                    case Mutation.Delete delete -> {
                        ResourceKey key = delete.key();
                        Resource before = requireCurrent(overlay, key, now);
                        checkVersion(before, delete.expectedVersion(), key);
                        overlay.put(key, null);
                        planned.add(new Planned(EventType.DELETED, key, null, before, next));
                    }
                }
            }
            for (Planned p : planned) {
                if (p.after() == null) {
                    objects.remove(p.key());
                } else {
                    objects.put(p.key(), p.after());
                }
                Event event = new Event(p.type(), p.key(), p.version(), p.object());
                log.add(event);
                publish(event);
            }
            revision = next;
            return results;
        }
    }

    @Override
    public long currentRevision() {
        synchronized (lock) {
            return revision;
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

    /** The stored resource under {@code key} if it is live (present and not expired) at {@code now}, else null. */
    private static Resource live(Map<ResourceKey, Resource> map, ResourceKey key, Instant now) {
        Resource resource = map.get(key);
        return resource == null || resource.isExpired(now) ? null : resource;
    }

    /** Like {@link #live} but sees the uncommitted state of the batch so far. */
    private Resource current(Map<ResourceKey, Resource> overlay, ResourceKey key, Instant now) {
        if (overlay.containsKey(key)) {
            Resource staged = overlay.get(key);
            return staged == null || staged.isExpired(now) ? null : staged;
        }
        return live(objects, key, now);
    }

    private Resource requireCurrent(Map<ResourceKey, Resource> overlay, ResourceKey key, Instant now) {
        Resource resource = current(overlay, key, now);
        if (resource == null) {
            throw new NotFoundException("no such resource: " + key, key.toString());
        }
        return resource;
    }

    private static void checkVersion(Resource current, Long expected, ResourceKey key) {
        if (expected != null && expected != current.version()) {
            throw new VersionConflictException(
                    "version " + expected + " is stale, current version is " + current.version(), key.toString());
        }
    }

    private static boolean matches(ListQuery query, ResourceKey key, Resource resource) {
        if (!query.plans().isEmpty() && query.plans().stream().noneMatch(p -> planMatches(p, key.plan(), query))) {
            return false;
        }
        for (Map.Entry<String, String> label : query.labelSelector().entrySet()) {
            if (!label.getValue().equals(resource.labels().get(label.getKey()))) {
                return false;
            }
        }
        if (query.fieldSelector().isEmpty()) {
            return true;
        }
        JsonNode body = resource.body();
        for (Map.Entry<String, String> field : query.fieldSelector().entrySet()) {
            JsonNode value = body.get(field.getKey());
            if (value == null) {
                return false;
            }
            String text = value.isString() ? value.stringValue() : value.toString();
            if (!field.getValue().equals(text)) {
                return false;
            }
        }
        return true;
    }

    private static boolean planMatches(String plan, String candidate, ListQuery query) {
        return candidate.equals(plan) || (query.includeSubPlans() && candidate.startsWith(plan + "."));
    }

    private static String encodeContinue(ResourceKey last) {
        String raw = last.plan() + "\n" + last.id();
        return Base64.getUrlEncoder().withoutPadding().encodeToString(raw.getBytes(StandardCharsets.UTF_8));
    }

    private static ResourceKey decodeContinue(ListQuery query) {
        if (query.continueToken() == null) {
            return null;
        }
        try {
            String raw = new String(Base64.getUrlDecoder().decode(query.continueToken()), StandardCharsets.UTF_8);
            int nl = raw.indexOf('\n');
            if (nl < 0) {
                throw new IllegalArgumentException("no separator");
            }
            return new ResourceKey(query.type(), raw.substring(0, nl), raw.substring(nl + 1));
        } catch (IllegalArgumentException e) {
            throw new InvalidException(ErrorCode.INVALID, "invalid continue token", List.of());
        }
    }
}
