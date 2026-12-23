package org.taskplan.server.operators.reconcile;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.taskplan.server.operators.client.SharedInformer;
import org.taskplan.server.operators.client.SharedInformer.EventHandler;

/**
 * A controller: informers feed a work queue of keys, and {@code workers} virtual threads reconcile the keys while this
 * replica leads (client-go controller, PRD-technical.md Built-in operators).
 *
 * <ul>
 *   <li>Wiring: {@link #watch} registers an informer whose events enqueue keys, the old and the new key set on an update, so
 *       dependants can be mapped to the key of their owner.
 *   <li>Leadership: with a {@link LeaderElection} only the leader runs workers. On becoming leader the controller enqueues
 *       every key in the caches, since events missed while not leading are not replayed. On losing leadership the queue is
 *       shut down and the workers exit after their current reconcile.
 *   <li>Results: a reconcile that returns {@link Result#requeueAfter} is requeued after that delay and its backoff is reset;
 *       {@link Result#requeue} is requeued with backoff; a thrown exception is requeued with backoff; success forgets the
 *       backoff of the key.
 * </ul>
 *
 * @param <K> the key type
 */
public final class Controller<K> implements AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger(Controller.class);

    private final String name;
    private final Reconciler<K> reconciler;
    private final int workers;
    private final LeaderElection election;
    private final ControllerMetrics metrics;
    /** Per registered informer: enqueues the keys of every object in its cache. */
    private final List<Runnable> cacheReplays = new ArrayList<>();

    private final ScheduledExecutorService electionThread;

    private volatile RateLimitedWorkQueue<K> queue; // non-null while leading
    private boolean leading; // guarded by this
    private boolean started; // guarded by this
    private boolean closed; // guarded by this

    /**
     * @param name the controller name, used in logs and metrics
     * @param workers the number of reconcile workers while leading
     * @param election the leader election, or {@code null} for a single replica that always leads
     * @param metrics the metrics hooks; {@link ControllerMetrics#NONE} for none
     */
    public Controller(
            String name, Reconciler<K> reconciler, int workers, LeaderElection election, ControllerMetrics metrics) {
        if (workers < 1) {
            throw new IllegalArgumentException("a controller needs at least one worker");
        }
        this.name = name;
        this.reconciler = reconciler;
        this.workers = workers;
        this.election = election;
        this.metrics = metrics;
        this.electionThread = Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread thread = new Thread(runnable, "taskplan-controller-" + name);
            thread.setDaemon(true);
            return thread;
        });
    }

    /**
     * Registers an informer: its add, update and delete events enqueue the keys of the objects. Before {@link #start}.
     *
     * @param keysOf the keys to reconcile for an object, for example its owner's key for a dependant
     */
    public synchronized <T> void watch(SharedInformer<T> informer, Function<T, Collection<K>> keysOf) {
        if (started) {
            throw new IllegalStateException("controller already started");
        }
        cacheReplays.add(() -> {
            for (T object : informer.list()) {
                enqueueAll(keysOf.apply(object));
            }
        });
        informer.addHandler(new EventHandler<T>() {
            @Override
            public void onAdd(T object) {
                enqueueAll(keysOf.apply(object));
            }

            @Override
            public void onUpdate(T oldObject, T newObject) {
                enqueueAll(keysOf.apply(oldObject));
                enqueueAll(keysOf.apply(newObject));
            }

            @Override
            public void onDelete(T lastObject) {
                enqueueAll(keysOf.apply(lastObject));
            }
        });
    }

    /** Enqueues a key directly, for example from a timer. Dropped while not leading. */
    public void enqueue(K key) {
        RateLimitedWorkQueue<K> current = queue;
        if (current != null) {
            current.add(key);
        }
    }

    /**
     * Starts the controller: with an election, its renewal runs every {@link LeaderElection#renewPeriod}, and the workers
     * start when this replica leads; without one, the workers start now.
     */
    public synchronized void start() {
        if (started) {
            throw new IllegalStateException("controller already started");
        }
        started = true;
        if (election == null) {
            becomeLeader();
            return;
        }
        Duration period = election.renewPeriod();
        electionThread.scheduleAtFixedRate(
                this::electionStep, 0, Math.max(1, period.toMillis()), TimeUnit.MILLISECONDS);
    }

    /** Whether this replica currently runs the workers. */
    public synchronized boolean isLeading() {
        return leading;
    }

    /** One election step; changes leadership when the outcome changed. */
    void electionStep() {
        try {
            boolean nowLeading = election.tick();
            synchronized (this) {
                if (closed) {
                    return;
                }
                if (nowLeading && !leading) {
                    becomeLeader();
                } else if (!nowLeading && leading) {
                    stopLeading();
                }
            }
        } catch (RuntimeException e) {
            LOG.warn("controller {}: leader election step failed", name, e);
        }
    }

    private synchronized void becomeLeader() {
        if (leading || closed) {
            return;
        }
        leading = true;
        metrics.leadership(name, true);
        RateLimitedWorkQueue<K> next =
                new RateLimitedWorkQueue<>(new ExponentialBackoff<>(), depth -> metrics.queueDepth(name, depth));
        queue = next;
        for (int i = 0; i < workers; i++) {
            Thread.ofVirtual().name("taskplan-" + name + "-worker-" + i).start(() -> work(next));
        }
        cacheReplays.forEach(Runnable::run);
        LOG.info("controller {}: leading with {} workers", name, workers);
    }

    private synchronized void stopLeading() {
        if (!leading) {
            return;
        }
        leading = false;
        RateLimitedWorkQueue<K> current = queue;
        queue = null;
        if (current != null) {
            current.shutDown();
        }
        metrics.leadership(name, false);
        LOG.info("controller {}: not leading, workers stopped", name);
    }

    private void enqueueAll(Collection<K> keys) {
        for (K key : keys) {
            enqueue(key);
        }
    }

    private void work(RateLimitedWorkQueue<K> own) {
        while (true) {
            K key;
            try {
                key = own.get();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
            if (key == null) {
                return; // shut down and drained
            }
            reconcileOne(own, key);
        }
    }

    private void reconcileOne(RateLimitedWorkQueue<K> own, K key) {
        long started = System.nanoTime();
        boolean failed = false;
        try {
            Result result = reconciler.reconcile(key);
            if (!result.requeueAfter().isZero()) {
                own.forget(key);
                own.addAfter(key, result.requeueAfter());
            } else if (result.rateLimited()) {
                own.addRateLimited(key);
            } else {
                own.forget(key);
            }
        } catch (Exception e) {
            failed = true;
            LOG.warn("controller {}: reconcile of {} failed, requeued with backoff", name, key, e);
            own.addRateLimited(key);
        } finally {
            own.done(key);
            metrics.reconcileFinished(name, Duration.ofNanos(System.nanoTime() - started), failed);
        }
    }

    @Override
    public void close() {
        synchronized (this) {
            if (closed) {
                return;
            }
            closed = true;
            stopLeading();
        }
        electionThread.shutdownNow();
        if (election != null) {
            election.release();
        }
    }
}
