package org.taskplan.server.operators.reconcile;

import java.time.Duration;

/**
 * Metrics hooks of a controller (PRD-technical.md, metrics): queue depth, reconcile latency and errors, and leadership. The
 * Prometheus binding (taskplan-17k.4) implements these; the default does nothing.
 */
public interface ControllerMetrics {

    /** Metrics that record nothing. */
    ControllerMetrics NONE = new ControllerMetrics() {};

    /** The number of ready keys in the queue of {@code controller}, after a change. */
    default void queueDepth(String controller, int depth) {}

    /** One reconcile finished: its latency, and whether it threw. */
    default void reconcileFinished(String controller, Duration latency, boolean failed) {}

    /** This replica started or stopped leading {@code controller}. */
    default void leadership(String controller, boolean leader) {}
}
