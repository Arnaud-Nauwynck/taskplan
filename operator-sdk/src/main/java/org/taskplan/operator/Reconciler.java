package org.taskplan.operator;

import java.time.Duration;

/**
 * The reconcile loop of an operator for one key (PRD.md, Operators): level-based and idempotent. It acts on the current state
 * (usually read from the informer cache), not on the event that queued the key, so duplicate or missed events are harmless.
 * It writes back only through the public API.
 *
 * @param <K> the key type
 */
@FunctionalInterface
public interface Reconciler<K> {

    /**
     * Brings the state of {@code key} towards the desired one.
     *
     * @return what to do next with the key
     * @throws Exception any failure: the key is requeued with the rate-limited backoff
     */
    Result reconcile(K key) throws Exception;

    /**
     * The outcome of one reconcile.
     *
     * @param requeue whether to reconcile the key again, after the rate-limited backoff
     * @param requeueAfter when non-null, reconcile again after this delay (and reset the backoff); implies a requeue
     */
    record Result(boolean requeue, Duration requeueAfter) {

        /** Done: nothing more to do until the next event. */
        public static Result done() {
            return new Result(false, null);
        }

        /** Reconcile again, after the rate-limited backoff of the key's failures. */
        public static Result rateLimited() {
            return new Result(true, null);
        }

        /** Reconcile again after {@code delay}, for example to wait for a deadline. */
        public static Result requeueAfter(Duration delay) {
            if (delay == null || delay.isNegative() || delay.isZero()) {
                throw new IllegalArgumentException("requeueAfter must be positive");
            }
            return new Result(true, delay);
        }
    }
}
