package org.taskplan.server.admission;

/**
 * A write-time rule run by the {@link AdmissionChain} (PRD.md, Admission hooks). Hooks are in-process beans registered by
 * {@link #name()}; external webhooks will implement the same contract later.
 *
 * <p>Hooks must be side-effect free and idempotent: the same request can be sent twice, and a {@code dryRun} write runs
 * the chain without persisting.
 */
public interface AdmissionHook {

    /** Whether a hook may patch the object (mutating phase) or only allow or reject it (validating phase). */
    enum Phase {
        /** Runs first, in {@link #order()} then {@link #name()} order; may return a JSON Patch for the object. */
        MUTATING,
        /** Runs after schema validation; every hook runs, any rejection fails the write. */
        VALIDATING
    }

    /** Unique name; named in the {@code hook} member of a rejection. */
    String name();

    /** The phase this hook runs in. */
    Phase phase();

    /** Sort key of mutating hooks: lower runs first. Ignored for validating hooks. */
    default int order() {
        return 0;
    }

    /**
     * True when the hook is an external call (a webhook). The validating phase runs such hooks in parallel; in-process
     * hooks run one after the other on the caller's thread.
     */
    default boolean remote() {
        return false;
    }

    /**
     * True when the decision depends on other resources in a way a concurrent write can invalidate. A validating hook
     * that returns true is run again inside the store's write serialization, just before the commit, so it must be
     * in-process, quick, and read the store rather than a cache.
     */
    default boolean atCommit() {
        return false;
    }

    /** Decides one request. Never null. */
    AdmissionResponse review(AdmissionRequest request);
}
