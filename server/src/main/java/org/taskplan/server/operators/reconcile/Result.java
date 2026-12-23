package org.taskplan.server.operators.reconcile;

import java.time.Duration;

/**
 * What a reconcile of one key asks for next. A reconcile that throws is requeued with the per-key backoff, as client-go does
 * for an error.
 *
 * @param rateLimited requeue the key with the per-key exponential backoff
 * @param requeueAfter requeue the key after this delay, without backoff; takes precedence over {@code rateLimited}, zero
 *     when unused
 */
public record Result(boolean rateLimited, Duration requeueAfter) {

    /** Nothing more to do for this key until an event or the next resync says otherwise. */
    public static Result done() {
        return new Result(false, Duration.ZERO);
    }

    /** Requeue with the per-key backoff, which grows while the key keeps asking for it. */
    public static Result requeue() {
        return new Result(true, Duration.ZERO);
    }

    /** Requeue after {@code delay}, without backoff. */
    public static Result requeueAfter(Duration delay) {
        if (delay == null || delay.isNegative()) {
            throw new IllegalArgumentException("requeueAfter must not be negative");
        }
        return new Result(false, delay);
    }
}
