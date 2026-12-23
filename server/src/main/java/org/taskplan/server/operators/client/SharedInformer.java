package org.taskplan.server.operators.client;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;
import org.taskplan.server.core.ApiExceptions.GoneException;
import org.taskplan.server.core.Event;
import org.taskplan.server.core.ListResult;
import org.taskplan.server.core.Resource;
import org.taskplan.server.core.ResourceKey;
import org.taskplan.server.operators.client.ApiClient.ApiWatch;
import org.taskplan.server.operators.client.ApiClient.ListOptions;
import org.taskplan.server.operators.client.ApiClient.WatchOptions;
import org.taskplan.server.watch.WatchItem;

/**
 * A local cache of one selection of resources, kept current by a watch (client-go's SharedInformer, PRD.md, Informer
 * contract):
 *
 * <ol>
 *   <li>list the selection and note the list's {@code version};
 *   <li>fill the cache, and call the handlers for what changed;
 *   <li>watch from that version and apply each event;
 *   <li>on a closed watch, resume from the last version applied; when the server answers Gone, list again.
 * </ol>
 *
 * <p>Changes are applied only when their version is newer than the cached one, so an object seen twice (in a page and
 * in a watch event, say) is applied once. Handlers run on the informer's thread, outside its lock. Indexers and handlers
 * are registered before {@link #start}.
 *
 * <p>Known limit: the label selector is evaluated on the new state of each change, so an object that leaves the selector is
 * not reported as deleted on the watch (only on the next relist). See the watch engine notes in PRD.md.
 *
 * @param <T> the cached object: a {@link Resource}, a {@code JsonNode} or a type the converter builds
 */
public final class SharedInformer<T> implements AutoCloseable {

    private static final System.Logger LOG = System.getLogger(SharedInformer.class.getName());

    /** Timing of an informer. */
    public record Settings(Duration bookmarkInterval, Duration resyncPeriod, Duration retryDelay) {

        /** The defaults: a 15 s idle interval, no periodic resync, a 1 s retry delay. */
        public static Settings defaults() {
            return new Settings(Duration.ofSeconds(15), null, Duration.ofSeconds(1));
        }
    }

    /** Callbacks for changes. Default methods do nothing. */
    public interface EventHandler<T> {
        default void onAdd(T object) {}

        default void onUpdate(T oldObject, T newObject) {}

        default void onDelete(T lastObject) {}
    }

    private record Entry<T>(Resource resource, T object) {}

    private final ApiClient client;
    private final ListOptions listOptions;
    private final Function<Resource, T> convert;
    private final Settings settings;
    private final Object lock = new Object();
    private final Map<ResourceKey, Entry<T>> cache = new HashMap<>(); // guarded by lock
    private final Map<String, Function<T, Collection<String>>> indexers = new LinkedHashMap<>();
    private final Map<String, Map<String, Set<ResourceKey>>> indexes = new HashMap<>(); // guarded by lock
    private final List<EventHandler<T>> handlers = new CopyOnWriteArrayList<>();
    private final AtomicBoolean started = new AtomicBoolean();
    private volatile boolean stopped;
    private volatile boolean synced;
    private volatile long lastVersion;
    private volatile ApiWatch watch;
    private volatile Thread thread;

    /**
     * @param listOptions the selection; {@code sinceVersion} is ignored, the informer sets its own versions
     * @param convert builds the cached object from a resource
     */
    public SharedInformer(ApiClient client, ListOptions listOptions, Function<Resource, T> convert, Settings settings) {
        this.client = client;
        this.listOptions = listOptions;
        this.convert = convert;
        this.settings = settings;
    }

    /** Adds an index: {@link #byIndex} finds the objects whose {@code keys} contain the value. Before {@link #start}. */
    public void addIndexer(String name, Function<T, Collection<String>> keys) {
        synchronized (lock) {
            requireNotStarted();
            indexers.put(name, keys);
            indexes.put(name, new HashMap<>());
        }
    }

    /** Adds a handler; it sees every change from the start of the informer. Before {@link #start}. */
    public void addHandler(EventHandler<T> handler) {
        synchronized (lock) {
            requireNotStarted();
            handlers.add(handler);
        }
    }

    private void requireNotStarted() {
        if (started.get()) {
            throw new IllegalStateException("informer already started");
        }
    }

    /** Starts the informer's thread: the first list, then the watch. */
    public void start() {
        if (!started.compareAndSet(false, true)) {
            throw new IllegalStateException("informer already started");
        }
        thread = Thread.ofVirtual().name("informer-" + listOptions.type()).start(this::run);
    }

    /** Whether the first list has filled the cache. */
    public boolean hasSynced() {
        return synced;
    }

    /** The list or watch revision the cache is current to. */
    public long lastVersion() {
        return lastVersion;
    }

    /** The cached object under {@code key}, when present. */
    public Optional<T> get(ResourceKey key) {
        synchronized (lock) {
            Entry<T> entry = cache.get(key);
            return entry == null ? Optional.empty() : Optional.of(entry.object());
        }
    }

    /** All cached objects. */
    public List<T> list() {
        synchronized (lock) {
            List<T> out = new ArrayList<>(cache.size());
            for (Entry<T> entry : cache.values()) {
                out.add(entry.object());
            }
            return out;
        }
    }

    /**
     * The cached objects whose index {@code name} contains {@code value}.
     *
     * @throws IllegalArgumentException when no such index was added
     */
    public List<T> byIndex(String name, String value) {
        synchronized (lock) {
            Map<String, Set<ResourceKey>> index = indexes.get(name);
            if (index == null) {
                throw new IllegalArgumentException("no index named '" + name + "'");
            }
            List<T> out = new ArrayList<>();
            for (ResourceKey key : index.getOrDefault(value, Set.of())) {
                out.add(cache.get(key).object());
            }
            return out;
        }
    }

    /** Stops the informer and waits for its thread to end. Calling it again is harmless. */
    @Override
    public void close() {
        stopped = true;
        closeWatch();
        Thread current = thread;
        if (current != null && current != Thread.currentThread()) {
            current.interrupt();
            try {
                current.join();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private void run() {
        while (!stopped) {
            try {
                relist();
                watchUntilGone();
            } catch (InterruptedException e) {
                break;
            } catch (GoneException e) {
                LOG.log(
                        System.Logger.Level.INFO,
                        "informer {0}: {1}; listing again",
                        listOptions.type(),
                        e.getMessage());
            } catch (RuntimeException e) {
                LOG.log(System.Logger.Level.WARNING, "informer " + listOptions.type() + " failed; retrying", e);
                if (!pause()) {
                    break;
                }
            } finally {
                closeWatch();
            }
        }
    }

    /** Lists every page of the selection and makes the cache equal to it. */
    private void relist() {
        Map<ResourceKey, Resource> listed = new HashMap<>();
        long revision = 0;
        String token = null;
        boolean first = true;
        do {
            ListResult page = client.list(listOptions.withContinue(token));
            if (first) {
                revision = page.revision();
                first = false;
            }
            for (Resource resource : page.items()) {
                listed.put(ResourceKey.of(resource), resource);
            }
            token = page.continueToken();
        } while (token != null);

        for (Resource resource : listed.values()) {
            upsert(resource);
        }
        List<T> removed = new ArrayList<>();
        synchronized (lock) {
            Set<ResourceKey> absent = new HashSet<>(cache.keySet());
            absent.removeAll(listed.keySet());
            for (ResourceKey key : absent) {
                removed.add(removeLocked(key).object());
            }
        }
        for (T object : removed) {
            for (EventHandler<T> handler : handlers) {
                dispatch(() -> handler.onDelete(object));
            }
        }
        lastVersion = revision;
        synced = true;
    }

    /**
     * Watches from the last applied version until the server answers Gone (the caller lists again) or the informer stops.
     * A closed watch is reopened from the last version applied.
     */
    private void watchUntilGone() throws InterruptedException {
        long nextResync = settings.resyncPeriod() == null
                ? 0
                : System.nanoTime() + settings.resyncPeriod().toNanos();
        while (!stopped) {
            ApiWatch current = watch;
            if (current == null) {
                current = client.watch(new WatchOptions(
                        listOptions.plan(),
                        listOptions.type(),
                        listOptions.inherit(),
                        listOptions.subtree(),
                        listOptions.labelSelector(),
                        listOptions.fieldSelector(),
                        lastVersion));
                watch = current;
            }
            WatchItem item = current.next(settings.bookmarkInterval());
            switch (item) {
                case WatchItem.Change change -> applyEvent(change.event());
                case WatchItem.Bookmark bookmark -> lastVersion = Math.max(lastVersion, bookmark.revision());
                case WatchItem.Closed closed -> {
                    closeWatch();
                    if (!stopped) {
                        LOG.log(
                                System.Logger.Level.INFO,
                                "informer {0} watch closed: {1}; resuming",
                                listOptions.type(),
                                closed.reason());
                        if (!pause()) {
                            return;
                        }
                    }
                }
            }
            if (settings.resyncPeriod() != null && System.nanoTime() - nextResync >= 0) {
                resync();
                nextResync = System.nanoTime() + settings.resyncPeriod().toNanos();
            }
        }
    }

    private void applyEvent(Event event) {
        switch (event.type()) {
            case ADDED, MODIFIED -> upsert(event.object());
            case DELETED -> {
                T removed = null;
                synchronized (lock) {
                    Entry<T> old = cache.get(event.key());
                    if (old != null && old.resource().version() < event.version()) {
                        removed = removeLocked(event.key()).object();
                    }
                }
                if (removed != null) {
                    T object = removed;
                    for (EventHandler<T> handler : handlers) {
                        dispatch(() -> handler.onDelete(object));
                    }
                }
            }
        }
        lastVersion = Math.max(lastVersion, event.version());
    }

    /** Stores {@code resource} unless the cache already has that version or a newer one, and reports the change. */
    private void upsert(Resource resource) {
        T object = convert.apply(resource);
        ResourceKey key = ResourceKey.of(resource);
        T previous;
        synchronized (lock) {
            Entry<T> old = cache.get(key);
            if (old != null && old.resource().version() >= resource.version()) {
                return;
            }
            cache.put(key, new Entry<>(resource, object));
            previous = old == null ? null : old.object();
            reindexLocked(key, previous, object);
        }
        for (EventHandler<T> handler : handlers) {
            if (previous == null) {
                dispatch(() -> handler.onAdd(object));
            } else {
                dispatch(() -> handler.onUpdate(previous, object));
            }
        }
    }

    /** Calls onUpdate for every cached object, as client-go does on resync. */
    private void resync() {
        for (T object : list()) {
            for (EventHandler<T> handler : handlers) {
                dispatch(() -> handler.onUpdate(object, object));
            }
        }
    }

    /** Removes the entry under {@code key}, which must exist. Caller holds the lock. */
    private Entry<T> removeLocked(ResourceKey key) {
        Entry<T> old = cache.remove(key);
        for (Map.Entry<String, Function<T, Collection<String>>> indexer : indexers.entrySet()) {
            removeFromIndex(
                    indexes.get(indexer.getKey()), key, indexer.getValue().apply(old.object()));
        }
        return old;
    }

    /** Moves the index entries of {@code key} from {@code previous} to {@code current}. Caller holds the lock. */
    private void reindexLocked(ResourceKey key, T previous, T current) {
        for (Map.Entry<String, Function<T, Collection<String>>> indexer : indexers.entrySet()) {
            Map<String, Set<ResourceKey>> index = indexes.get(indexer.getKey());
            if (previous != null) {
                removeFromIndex(index, key, indexer.getValue().apply(previous));
            }
            for (String value : indexer.getValue().apply(current)) {
                index.computeIfAbsent(value, v -> new HashSet<>()).add(key);
            }
        }
    }

    private static void removeFromIndex(
            Map<String, Set<ResourceKey>> index, ResourceKey key, Collection<String> values) {
        for (String value : values) {
            Set<ResourceKey> keys = index.get(value);
            if (keys != null) {
                keys.remove(key);
                if (keys.isEmpty()) {
                    index.remove(value);
                }
            }
        }
    }

    /** Runs one handler call; a failing handler is logged and does not stop the informer. */
    private void dispatch(Runnable call) {
        try {
            call.run();
        } catch (RuntimeException e) {
            LOG.log(System.Logger.Level.WARNING, "informer " + listOptions.type() + " handler failed", e);
        }
    }

    /** Sleeps before a retry; false when the informer was stopped meanwhile. */
    private boolean pause() {
        try {
            Thread.sleep(settings.retryDelay().toMillis());
            return !stopped;
        } catch (InterruptedException e) {
            return false;
        }
    }

    private void closeWatch() {
        ApiWatch current = watch;
        watch = null;
        if (current != null) {
            current.close();
        }
    }
}
