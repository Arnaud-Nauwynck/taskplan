package org.taskplan.operator;

import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Objects;
import java.util.function.Function;
import org.taskplan.client.api.ApiClient;
import org.taskplan.client.informer.SharedInformer;

/**
 * An operator: informers feed a rate-limited work queue of keys, and {@code workers} virtual threads run the
 * {@link Reconciler} on them (client-go controller, PRD-technical.md, Built-in operators).
 *
 * <ul>
 *   <li>Events only enqueue keys: {@link #watch} maps each informer event to the keys to reconcile (for example the owner of
 *       a dependant). A reconcile reads the current state, so a lost event is repaired by the next one or by a resync.
 *   <li>With {@link Builder#leaderElection}, workers run only while this replica holds the operator's lease
 *       ({@link LeaderElector}). Gaining leadership enqueues every cached key, so the new leader reconciles everything; losing
 *       it shuts the queue down, and in-flight reconciles finish without new ones starting.
 *   <li>Without leader election, the controller leads from {@link #start}.
 * </ul>
 *
 * <p>Usage: build the controller, register the informers with {@link #watch} (before {@link #start}), then start it.
 *
 * @param <K> the key type of the queue
 */
public final class Controller<K> implements AutoCloseable {

    private static final System.Logger LOG = System.getLogger(Controller.class.getName());

    /** Observes the reconciles. Called on worker threads. */
    public interface Metrics {
        /** No-op. */
        Metrics NONE = (latency, failed) -> {};

        /**
         * One reconcile finished.
         *
         * @param latency how long the reconcile took
         * @param failed whether it threw
         */
        void reconcileFinished(Duration latency, boolean failed);
    }

    /** An informer registered with {@link #watch}, and the keys its objects map to. */
    private record Watch<T, K>(SharedInformer<T> informer, Function<T, Collection<K>> keysOf) {

        /** Enqueues the keys of every cached object: what a new leader reconciles first. */
        void enqueueCached(RateLimitedWorkQueue<K> term) {
            for (T object : informer.list()) {
                for (K key : keysOf.apply(object)) {
                    term.add(key);
                }
            }
        }
    }

    private final String name;
    private final Reconciler<K> reconciler;
    private final ExponentialBackoff backoff;
    private final int workers;
    private final Metrics metrics;
    private final Clock clock;
    private final ApiClient leaseApi; // null without leader election
    private final Duration leaseTtl;
    private final List<Watch<?, K>> watches = new ArrayList<>();
    private final Object lock = new Object();
    private final List<Thread> workerThreads = new ArrayList<>(); // guarded by lock
    private RateLimitedWorkQueue<K> queue; // the queue of the current leadership term; guarded by lock
    private LeaderElector elector; // guarded by lock
    private boolean started; // guarded by lock
    private boolean closed; // guarded by lock

    private Controller(Builder<K> builder) {
        this.name = builder.name;
        this.reconciler = builder.reconciler;
        this.backoff = builder.backoff;
        this.workers = builder.workers;
        this.metrics = builder.metrics;
        this.clock = builder.clock;
        this.leaseApi = builder.leaseApi;
        this.leaseTtl = builder.leaseTtl;
    }

    /**
     * @param name the operator name: its log name, and the name of its leader lease
     * @param reconciler the reconcile loop
     * @param <K> the key type
     */
    public static <K> Builder<K> builder(String name, Reconciler<K> reconciler) {
        return new Builder<>(name, reconciler);
    }

    /** Builds a {@link Controller}. */
    public static final class Builder<K> {
        private final String name;
        private final Reconciler<K> reconciler;
        private ExponentialBackoff backoff = ExponentialBackoff.defaults();
        private int workers = 2;
        private Metrics metrics = Metrics.NONE;
        private Clock clock = Clock.systemUTC();
        private ApiClient leaseApi;
        private Duration leaseTtl;

        private Builder(String name, Reconciler<K> reconciler) {
            this.name = Objects.requireNonNull(name, "name");
            this.reconciler = Objects.requireNonNull(reconciler, "reconciler");
        }

        /** The number of worker threads; at least 1. Default 2. */
        public Builder<K> workers(int workers) {
            if (workers < 1) {
                throw new IllegalArgumentException("workers must be at least 1");
            }
            this.workers = workers;
            return this;
        }

        /** The requeue delays after failures. Default: 5 ms doubling up to 1000 s. */
        public Builder<K> backoff(ExponentialBackoff backoff) {
            this.backoff = Objects.requireNonNull(backoff, "backoff");
            return this;
        }

        /** Observes the reconciles. */
        public Builder<K> metrics(Metrics metrics) {
            this.metrics = Objects.requireNonNull(metrics, "metrics");
            return this;
        }

        /** The local clock of the leader elector. Default: the system UTC clock. */
        public Builder<K> clock(Clock clock) {
            this.clock = Objects.requireNonNull(clock, "clock");
            return this;
        }

        /**
         * Enables leader election: only the replica holding the lease {@code operator.<name>} reconciles.
         *
         * @param api a client allowed to manage {@code lease} in the root plan
         * @param ttl the lease lifetime; renewals run every third of it
         */
        public Builder<K> leaderElection(ApiClient api, Duration ttl) {
            this.leaseApi = Objects.requireNonNull(api, "api");
            this.leaseTtl = Objects.requireNonNull(ttl, "ttl");
            return this;
        }

        public Controller<K> build() {
            return new Controller<>(this);
        }
    }

    /**
     * Registers an informer: each add, update (the new object) and delete event enqueues the keys {@code keysOf} gives for
     * the object. Must be called before {@link #start}; the controller starts the informer.
     *
     * @throws IllegalStateException when the controller already started
     */
    public <T> Controller<K> watch(SharedInformer<T> informer, Function<T, Collection<K>> keysOf) {
        Objects.requireNonNull(informer, "informer");
        Objects.requireNonNull(keysOf, "keysOf");
        synchronized (lock) {
            if (started) {
                throw new IllegalStateException("watch must be called before start");
            }
            watches.add(new Watch<>(informer, keysOf));
        }
        informer.addHandler(new SharedInformer.EventHandler<T>() {
            @Override
            public void onAdd(T object) {
                enqueueAll(keysOf.apply(object));
            }

            @Override
            public void onUpdate(T oldObject, T newObject) {
                enqueueAll(keysOf.apply(newObject));
            }

            @Override
            public void onDelete(T lastObject) {
                enqueueAll(keysOf.apply(lastObject));
            }
        });
        return this;
    }

    /** Starts the informers, then the leader election (or the workers directly, without election). */
    public void start() {
        LeaderElector startedElector = null;
        synchronized (lock) {
            if (started || closed) {
                throw new IllegalStateException("controller already started or closed");
            }
            started = true;
            if (leaseApi != null) {
                elector = new LeaderElector(leaseApi, name, leaseTtl, clock, new LeaderElector.Listener() {
                    @Override
                    public void startedLeading() {
                        startLeading();
                    }

                    @Override
                    public void stoppedLeading() {
                        stopLeading();
                    }
                });
                startedElector = elector;
            }
        }
        for (Watch<?, K> watch : watches) {
            watch.informer().start();
        }
        if (startedElector != null) {
            startedElector.start();
        } else {
            startLeading();
        }
    }

    /** The keys waiting in the queue of the current term; 0 when this replica does not lead. */
    public int queueDepth() {
        synchronized (lock) {
            return queue == null ? 0 : queue.size();
        }
    }

    /** Whether this replica currently runs the workers. */
    public boolean isLeader() {
        synchronized (lock) {
            return queue != null;
        }
    }

    /** Stops the election (releasing the lease), the workers and the informers. Calling it again is harmless. */
    @Override
    public void close() {
        LeaderElector current;
        synchronized (lock) {
            if (closed) {
                return;
            }
            closed = true;
            current = elector;
        }
        if (current != null) {
            current.close();
        }
        stopLeading();
        List<Thread> threads;
        synchronized (lock) {
            threads = new ArrayList<>(workerThreads);
            workerThreads.clear();
        }
        for (Thread thread : threads) {
            try {
                thread.join();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        for (Watch<?, K> watch : watches) {
            watch.informer().close();
        }
    }

    /** Opens a new leadership term: a fresh queue, the workers, and every cached key enqueued. */
    private void startLeading() {
        RateLimitedWorkQueue<K> term;
        synchronized (lock) {
            if (queue != null || closed) {
                return;
            }
            term = new RateLimitedWorkQueue<>(backoff);
            queue = term;
            for (int i = 0; i < workers; i++) {
                Thread worker = Thread.ofVirtual().name(name + "-worker-" + i).unstarted(() -> work(term));
                workerThreads.add(worker);
                worker.start();
            }
        }
        LOG.log(System.Logger.Level.INFO, "operator {0} leads: reconciling", name);
        for (Watch<?, K> watch : watches) {
            watch.enqueueCached(term);
        }
    }

    /** Ends the current term: the queue is shut down, so the workers exit after their in-flight reconcile. */
    private void stopLeading() {
        RateLimitedWorkQueue<K> term;
        synchronized (lock) {
            term = queue;
            queue = null;
        }
        if (term != null) {
            term.shutdown();
            LOG.log(System.Logger.Level.INFO, "operator {0} stopped reconciling", name);
        }
    }

    private void work(RateLimitedWorkQueue<K> term) {
        while (true) {
            K key;
            try {
                key = term.get();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
            if (key == null) {
                return;
            }
            long started = System.nanoTime();
            boolean failed = false;
            try {
                Reconciler.Result result = reconciler.reconcile(key);
                if (result.requeueAfter() != null) {
                    term.forget(key);
                    term.addAfter(key, result.requeueAfter());
                } else if (result.requeue()) {
                    term.addRateLimited(key);
                } else {
                    term.forget(key);
                }
            } catch (Exception e) {
                failed = true;
                LOG.log(System.Logger.Level.WARNING, "operator " + name + " reconcile of " + key + " failed", e);
                term.addRateLimited(key);
            } finally {
                term.done(key);
                metrics.reconcileFinished(Duration.ofNanos(System.nanoTime() - started), failed);
            }
        }
    }

    private void enqueueAll(Collection<K> keys) {
        RateLimitedWorkQueue<K> current;
        synchronized (lock) {
            current = queue;
        }
        if (current != null) {
            for (K key : keys) {
                current.add(key);
            }
        }
    }
}
