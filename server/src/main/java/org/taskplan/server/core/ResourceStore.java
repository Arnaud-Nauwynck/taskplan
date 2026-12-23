package org.taskplan.server.core;

import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.function.Consumer;
import java.util.function.LongConsumer;

/**
 * Storage SPI of the generic core (PRD-technical.md, Storage). Backends: the file backend (v1, single writer) and
 * PostgreSQL later. Every backend must pass the contract suite {@code ResourceStoreContract}.
 *
 * <p>Semantics shared by all backends:
 * <ul>
 *   <li>One global, monotonic revision orders all writes. Each write sets the resource's {@code version} to its
 *       revision and emits exactly one {@link Event} with that version.
 *   <li>A resource whose {@code expireTime} has passed is absent: reads and lists skip it and a create on its key
 *       replaces it.
 *   <li>A batch commits all of its mutations or none; events are emitted in mutation order.
 *   <li>Optimistic concurrency: an update or delete with an expected version fails with a version conflict when the
 *       stored version differs.
 * </ul>
 */
public interface ResourceStore {

    /** The current resource under {@code key}, or empty when absent or expired. */
    Optional<Resource> get(ResourceKey key);

    /**
     * The stored resources whose {@code expireTime} has passed at the store's time: the reaper's work list. A resource is
     * absent to reads and lists from the moment it expires; this only finds those still stored.
     */
    List<Resource> expired();

    /**
     * The stored resource under {@code key} when its {@code expireTime} has passed at the store's time, else empty. The
     * single-key form of {@link #expired()}, so a read can reap the one resource it found expired without scanning the store.
     */
    Optional<Resource> expiredUnder(ResourceKey key);

    /** One page of resources matching {@code query}, ordered by (plan, id). */
    ListResult list(ListQuery query);

    /**
     * Every live resource of {@code type} whose id is {@code id}, in any plan. Used for the tree-wide id uniqueness check, so
     * a backend should answer it from an index rather than a scan; the default scans the type.
     */
    default List<Resource> withId(String type, String id) {
        return list(ListQuery.all(type)).items().stream()
                .filter(resource -> resource.id().equals(id))
                .toList();
    }

    /**
     * Commits the mutations atomically.
     *
     * @return the stored resources of the create and update mutations, in batch order
     * @throws org.taskplan.server.core.ApiExceptions.AlreadyExistsException create on a live key
     * @throws org.taskplan.server.core.ApiExceptions.NotFoundException update or delete of an absent key
     * @throws org.taskplan.server.core.ApiExceptions.VersionConflictException expected version mismatch
     */
    List<Resource> commit(List<Mutation> mutations);

    /**
     * Like {@link #commit(List)}, with a precondition evaluated inside the write serialization: {@code guard} runs after
     * every earlier write is committed and before this one is applied, and no other write commits in between. It may read
     * this store (from the calling thread only) but must not write to it, and should be quick. What it throws aborts the
     * batch, which then writes nothing.
     */
    List<Resource> commit(List<Mutation> mutations, Runnable guard);

    /** Shorthand for a single create. */
    default Resource create(Resource resource) {
        return commit(List.of(new Mutation.Create(resource))).getFirst();
    }

    /** Shorthand for a single update. */
    default Resource update(Resource resource, Long expectedVersion) {
        return commit(List.of(new Mutation.Update(resource, expectedVersion))).getFirst();
    }

    /** Shorthand for a single delete. */
    default void delete(ResourceKey key, Long expectedVersion) {
        commit(List.of(new Mutation.Delete(key, expectedVersion)));
    }

    /** The revision of the last committed write, 0 when none. */
    long currentRevision();

    /**
     * Persists the current state so that a copy of the store's directory restores at least the returned revision, and
     * returns that revision. Writers are not blocked. Only durable backends keep snapshots; the default throws.
     *
     * @throws UnsupportedOperationException when the backend keeps no snapshots
     */
    default long snapshot() {
        throw new UnsupportedOperationException("this store keeps no snapshots");
    }

    /**
     * One page of the audit log matching {@code query}, oldest first. Every committed mutation has exactly one record, written
     * in the same atomic write as the resource; compaction of the event stream never removes records.
     */
    AuditPage audit(AuditQuery query);

    /**
     * Declares the indexes of a type: its {@code indexedFields} and {@code references}. A backend may keep in-memory indexes
     * for them; the default keeps none and lists scan. Replaces any earlier declaration of the same type.
     */
    default void declareIndexes(TypeDefinition definition) {}

    /** Drops the indexes declared for a type, when the type is removed. */
    default void dropIndexes(String type) {}

    /**
     * Delivers the events with revision greater than {@code fromRevision} in order, then every later event as it is
     * committed. Replay and registration are atomic: no event is missed or duplicated. Listeners run on the writing
     * thread and must return quickly.
     *
     * @throws org.taskplan.server.core.ApiExceptions.GoneException when {@code fromRevision} is older than the
     *     retained history
     */
    Subscription watch(long fromRevision, Consumer<Event> listener);

    /**
     * Like {@link #watch(long, Consumer)}, and also tells the watcher when it lost events: a backend that delivers the
     * writes of other instances can find them compacted before it read them. {@code onGone} then receives the compacted
     * revision: events after the last delivered one and at or below that revision will never be delivered, so state
     * built from the events must be listed again. It is called on the delivery thread, before the first event after the
     * gap, and the subscription stays active.
     *
     * <p>The default never calls {@code onGone}: it is for backends that deliver every write as they commit it.
     */
    default Subscription watch(long fromRevision, Consumer<Event> listener, LongConsumer onGone) {
        return watch(fromRevision, listener);
    }

    /**
     * Drops events with revision at or below {@code upToRevision}. Later watches from an older revision fail with Gone.
     */
    void compact(long upToRevision);

    /**
     * Next day-based id for {@code day}: {@code YYYY-MM-DD:N} with N starting at 1 per day string. Counters are keyed by
     * the day string, so ids are never reissued.
     */
    String nextDayId(LocalDate day);

    /** An active watch; closing it stops delivery. */
    interface Subscription extends AutoCloseable {
        @Override
        void close();
    }
}
