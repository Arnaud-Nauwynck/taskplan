package org.taskplan.server.admission;

import java.time.Duration;
import org.taskplan.server.admission.AdmissionHook.Phase;

/**
 * Metrics hook of the admission hooks (PRD-technical.md, Observability: latency, rejections, errors and timeouts per hook).
 * The Prometheus binding is {@link org.taskplan.server.metrics.TaskplanMetrics}; the default records nothing.
 */
@FunctionalInterface
public interface AdmissionMetrics {

    /** Metrics that record nothing. */
    AdmissionMetrics NONE = (hook, phase, outcome, latency) -> {};

    /** How one review of one hook ended. */
    enum Outcome {
        /** The hook allowed the write. */
        ALLOWED,
        /** The hook rejected the write. */
        REJECTED,
        /** The hook failed (exception, no decision); the failure policy decided the write. */
        ERROR,
        /** The hook timed out (a webhook call past its timeout). */
        TIMEOUT
    }

    /** One review of {@code hook} finished, with its latency and outcome. */
    void hookReviewed(String hook, Phase phase, Outcome outcome, Duration latency);
}
