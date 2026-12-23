package org.taskplan.client.informer;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import org.taskplan.client.api.ApiClient;
import org.taskplan.client.api.ApiClient.ApiWatch;
import org.taskplan.client.api.ApiClient.ListOptions;
import org.taskplan.client.api.ApiClient.WatchOptions;
import org.taskplan.client.api.ApiException;
import org.taskplan.client.api.GoneException;
import org.taskplan.client.api.ListPage;
import org.taskplan.client.api.WatchItem;
import org.taskplan.client.model.Resource;

/**
 * A local cache of one selection of resources, kept current by a watch (the client-go SharedInformer, PRD.md, Informer
 * contract):
 *
 * <ol>
 *   <li>list the selection, every page, and note the list's {@code version};
 *   <li>make the cache equal to the list, calling the handlers for what changed (including deletes missed while away);
 *   <li>watch from that version and apply each change;
 *   <li>when the watch closes, resume from the last version applied, after a backoff with jitter; when the server answers
 *       410 Gone, list again.
 * </ol>
 *
 * <p>A change is applied only when its version is newer than the cached one, so an object seen twice (in a page and in a
 * watch event, say) is applied once. Everything runs on one virtual thread, so handlers are called one at a time and in
 * order. Handlers and indexers are registered before {@link #start}. A 401 or 403 stops the informer: retrying cannot help.
 *
 * <p>Known limit (PRD.md, watch semantics): the label selector is evaluated on the new state of each change, so an object
 * that leaves the selector is reported as deleted only on the next relist.
 *
 * @param <T> the cached object, built from each resource by the converter
 */
public final class SharedInformer<T> implements AutoCloseable {

    private static final System.Logger LOG = System.getLogger(SharedInformer.class.getName());

    /**
     * Timing of an informer.
     *
     * @param idleWait how long one wait for a watch item lasts when nothing arrives (also the granularity of resync)
     * @param resyncPeriod how often every cached object is passed to {@code onUpdate} again, or null for never
     * @param retryDelay the first delay before a retry; it doubles on each consecutive failure
     * @param maxRetryDelay the cap of that delay
     */
    public record Settings(Duration idleWait, Duration resyncPeriod, Duration retryDelay, Duration maxRetryDelay) {

        /** The defaults: a 15 s idle wait, no periodic resync, retries from 1 s up to 30 s. */
        public static Settings defaults() {
            return new Settings(Duration.ofSeconds(15), null, Duration.ofSeconds(1), Duration.ofSeconds(30));
        }
    }

    /** Callbacks for changes. Default methods do nothing. */
    public interface EventHandler<T> {
        default void onAdd(T object) {}

        default void onUpdate(T oldObject, T newObject) {}

        default void onDelete(T lastObject) {}
    }

    /** A cached object: its resource (for the versions) and the converted value. */
    private record Entry<T>(Resource resource, T object) {}

    /** The cache key: a resource is identified by its plan and id within the informer's type. */
    private record Key(String plan, String id) {

        static Key of(Resource resource) {
            return new Key(resource.plan(), resource.id());
        }
    }

    private final ApiClient client;
    private final ListOptions listOptions;
    private final Function<Resource, T> convert;
    private final Settings settings;
    private final Object lock = new Object();
    private final Map<Key, Entry<T>> cache = new HashMap<>(); // guarded by lock
    private final Map<String, Function<T, Collection<String>>> indexers = new LinkedHashMap<>();
    private final Map<String, Map<String, Set<Key>>> indexes = new HashMap<>(); // guarded by lock
    private final List<EventHandler<T>> handlers = new CopyOnWriteArrayList<>();
    private final AtomicBoolean started = new AtomicBoolean();
    private final AtomicBoolean stopped = new AtomicBoolean();
    private volatile boolean synced;
    private volatile long lastVersion;
    private final AtomicReference<ApiWatch> watch = new AtomicReference<>();
    private volatile Thread thread;
    private int failures; // consecutive failures; only the informer thread touches it

    /**
     * @param client the API client (HTTP or in-process)
     * @param listOptions the selection; its {@code continueToken} is ignored, the informer pages on its own
     * @param convert builds the cached object from a resource
     * @param settings the timing
     */
    public SharedInformer(ApiClient client, ListOptions listOptions, Function<Resource, T> convert, Settings settings) {
        this.client = Objects.requireNonNull(client, "client");
        this.listOptions = Objects.requireNonNull(listOptions, "listOptions");
        this.convert = Objects.requireNonNull(convert, "convert");
        this.settings = Objects.requireNonNull(settings, "settings");
    }

    /** Adds an index: {@link #byIndex} finds the objects whose key set contains the value. Before {@link #start}. */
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
        if (thread != null) {
            throw new IllegalStateException("informer already started");
        }
    }

    /** Starts the informer's thread: the first list, then the watch. */
    public void start() {
        synchronized (lock) {
            if (thread != null || stopped.get()) {
                throw new IllegalStateException("informer already started or closed");
            }
            thread = Thread.ofVirtual().name("informer-" + listOptions.type()).unstarted(this::run);
        }
        thread.start();
    }

    /** Whether the first list has filled the cache. */
    public boolean hasSynced() {
        return synced;
    }

    /** The list or watch revision the cache is current to. */
    public long lastVersion() {
        return lastVersion;
    }

    /** The cached object of {@code plan}/{@code id}, when present. */
    public Optional<T> get(String plan, String id) {
        synchronized (lock) {
            Entry<T> entry = cache.get(new Key(plan, id));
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
            Map<String, Set<Key>> index = indexes.get(name);
            if (index == null) {
                throw new IllegalArgumentException("no index named '" + name + "'");
            }
            List<T> out = new ArrayList<>();
            for (Key key : index.getOrDefault(value, Set.of())) {
                out.add(cache.get(key).object());
            }
            return out;
        }
    }

    /**
     * Stops the informer, closes its watch and waits for its thread to end. Calling it again is harmless. Handlers are not
     * called after it returns.
     */
    @Override
    public void close() {
        stopped.set(true);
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
        try {
            while (!stopped.get()) {
                try {
                    relist();
                    watchUntilGone();
                } catch (GoneException e) {
                    LOG.log(
                            System.Logger.Level.INFO,
                            "informer {0}: {1}; listing again",
                            listOptions.type(),
                            e.getMessage());
                    failures = 0;
                } catch (InterruptedException e) {
                    break;
                } catch (ApiException e) {
                    if (e.status() == 401 || e.status() == 403) {
                        LOG.log(
                                System.Logger.Level.ERROR,
                                "informer {0} stopped: {1}",
                                listOptions.type(),
                                e.getMessage());
                        break;
                    }
                    if (!retryAfterFailure(e)) {
                        break;
                    }
                } catch (RuntimeException e) {
                    if (!retryAfterFailure(e)) {
                        break;
                    }
                } finally {
                    closeWatch();
                }
            }
        } finally {
            closeWatch();
        }
    }

    /** Logs the failure and sleeps before the next attempt; false when the informer was stopped meanwhile. */
    private boolean retryAfterFailure(RuntimeException e) {
        if (stopped.get()) {
            return false;
        }
        LOG.log(System.Logger.Level.WARNING, "informer " + listOptions.type() + " failed; retrying", e);
        return pauseAfterFailure();
    }

    /** Lists every page of the selection and makes the cache equal to it. */
    private void relist() {
        Map<Key, Resource> listed = new HashMap<>();
        long revision = 0;
        String token = null;
        boolean first = true;
        do {
            ListPage page = client.list(listOptions.withContinue(token));
            if (first) {
                revision = page.version();
                first = false;
            }
            for (Resource resource : page.items()) {
                listed.put(Key.of(resource), resource);
            }
            token = page.continueToken();
        } while (token != null);

        for (Resource resource : listed.values()) {
            upsert(resource);
        }
        List<T> removed = new ArrayList<>();
        synchronized (lock) {
            Set<Key> absent = new HashSet<>(cache.keySet());
            absent.removeAll(listed.keySet());
            for (Key key : absent) {
                removed.add(removeLocked(key).object());
            }
        }
        for (T object : removed) {
            dispatchDelete(object);
        }
        lastVersion = revision;
        synced = true;
        failures = 0;
    }

    /**
     * Watches from the last applied version until the server answers Gone (the caller lists again) or the informer stops. A
     * closed watch is reopened from the last version applied, after a backoff.
     */
    private void watchUntilGone() throws InterruptedException {
        long nextResync = settings.resyncPeriod() == null
                ? 0
                : System.nanoTime() + settings.resyncPeriod().toNanos();
        while (!stopped.get()) {
            ApiWatch current = watch.get();
            if (current == null) {
                current = client.watch(new WatchOptions(
                        listOptions.plan(),
                        List.of(listOptions.type()),
                        listOptions.inherit(),
                        listOptions.labelSelector(),
                        listOptions.fieldSelector(),
                        lastVersion));
                watch.set(current);
            }
            WatchItem item = current.next(settings.idleWait());
            switch (item) {
                case WatchItem.Change change -> {
                    failures = 0;
                    applyChange(change);
                }
                case WatchItem.Bookmark bookmark -> {
                    failures = 0;
                    lastVersion = Math.max(lastVersion, bookmark.version());
                }
                case WatchItem.Idle idle -> {
                    // nothing came within the idle wait: only the resync below
                }
                case WatchItem.Closed closed -> {
                    closeWatch();
                    if (stopped.get()) {
                        return;
                    }
                    LOG.log(
                            System.Logger.Level.INFO,
                            "informer {0} watch closed: {1}; resuming from {2}",
                            listOptions.type(),
                            closed.reason(),
                            lastVersion);
                    if (!pauseAfterFailure()) {
                        return;
                    }
                }
            }
            if (settings.resyncPeriod() != null && System.nanoTime() - nextResync >= 0) {
                resync();
                nextResync = System.nanoTime() + settings.resyncPeriod().toNanos();
            }
        }
    }

    private void applyChange(WatchItem.Change change) {
        Resource resource = change.object();
        if ("DELETED".equals(change.type())) {
            T removed = null;
            synchronized (lock) {
                Entry<T> old = cache.get(Key.of(resource));
                if (old != null && version(old.resource()) < change.version()) {
                    removed = removeLocked(Key.of(resource)).object();
                }
            }
            if (removed != null) {
                dispatchDelete(removed);
            }
        } else {
            upsert(resource);
        }
        lastVersion = Math.max(lastVersion, change.version());
    }

    /** Stores {@code resource} unless the cache already has that version or a newer one, and reports the change. */
    private void upsert(Resource resource) {
        T object = convert.apply(resource);
        Key key = Key.of(resource);
        T previous;
        synchronized (lock) {
            Entry<T> old = cache.get(key);
            if (old != null && version(old.resource()) >= version(resource)) {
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

    private void dispatchDelete(T object) {
        for (EventHandler<T> handler : handlers) {
            dispatch(() -> handler.onDelete(object));
        }
    }

    /** Removes the entry under {@code key}, which must exist. Caller holds the lock. */
    private Entry<T> removeLocked(Key key) {
        Entry<T> old = cache.remove(key);
        for (Map.Entry<String, Function<T, Collection<String>>> indexer : indexers.entrySet()) {
            removeFromIndex(
                    indexes.get(indexer.getKey()), key, indexer.getValue().apply(old.object()));
        }
        return old;
    }

    /** Moves the index entries of {@code key} from {@code previous} to {@code current}. Caller holds the lock. */
    private void reindexLocked(Key key, T previous, T current) {
        for (Map.Entry<String, Function<T, Collection<String>>> indexer : indexers.entrySet()) {
            Map<String, Set<Key>> index = indexes.get(indexer.getKey());
            if (previous != null) {
                removeFromIndex(index, key, indexer.getValue().apply(previous));
            }
            for (String value : indexer.getValue().apply(current)) {
                index.computeIfAbsent(value, v -> new HashSet<>()).add(key);
            }
        }
    }

    private static void removeFromIndex(Map<String, Set<Key>> index, Key key, Collection<String> values) {
        for (String value : values) {
            Set<Key> keys = index.get(value);
            if (keys != null) {
                keys.remove(key);
                if (keys.isEmpty()) {
                    index.remove(value);
                }
            }
        }
    }

    private static long version(Resource resource) {
        return resource.version() == null ? 0 : resource.version();
    }

    /** Runs one handler call; a failing handler is logged and does not stop the informer. */
    private void dispatch(Runnable call) {
        try {
            call.run();
        } catch (RuntimeException e) {
            LOG.log(System.Logger.Level.WARNING, "informer " + listOptions.type() + " handler failed", e);
        }
    }

    /**
     * Sleeps before a retry: the retry delay doubled for each consecutive failure, capped, with jitter in [50 %, 100 %] of
     * that. False when the informer was stopped meanwhile.
     */
    private boolean pauseAfterFailure() {
        failures++;
        long base = settings.retryDelay().toMillis();
        long cap = settings.maxRetryDelay().toMillis();
        long delay = Math.min(cap, base << Math.min(failures - 1, 20));
        long jittered = delay / 2 + ThreadLocalRandom.current().nextLong(delay / 2 + 1);
        try {
            Thread.sleep(Math.max(0, jittered));
            return !stopped.get();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    private void closeWatch() {
        ApiWatch current = watch.getAndSet(null); // atomic: a watch set concurrently is never lost
        if (current != null) {
            current.close();
        }
    }
}
