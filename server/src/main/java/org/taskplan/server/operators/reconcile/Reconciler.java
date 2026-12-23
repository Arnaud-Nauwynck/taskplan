package org.taskplan.server.operators.reconcile;

/**
 * Reconciles one key. Level-based and idempotent: it acts on the current cache state, not on the events that led to it, so
 * duplicate or missed events are harmless. A thrown exception requeues the key with backoff.
 *
 * @param <K> the key type, compared by {@code equals}
 */
@FunctionalInterface
public interface Reconciler<K> {

    /** Brings the state of {@code key} towards the desired state. */
    Result reconcile(K key) throws Exception;
}
