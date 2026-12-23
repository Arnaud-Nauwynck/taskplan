package org.taskplan.server.core;

import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.function.Consumer;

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

    /** One page of resources matching {@code query}, ordered by (plan, id). */
    ListResult list(ListQuery query);

    /**
     * Commits the mutations atomically.
     *
     * @return the stored resources of the create and update mutations, in batch order
     * @throws org.taskplan.server.core.ApiExceptions.AlreadyExistsException create on a live key
     * @throws org.taskplan.server.core.ApiExceptions.NotFoundException update or delete of an absent key
     * @throws org.taskplan.server.core.ApiExceptions.VersionConflictException expected version mismatch
     */
    List<Resource> commit(List<Mutation> mutations);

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
     * Delivers the events with revision greater than {@code fromRevision} in order, then every later event as it is
     * committed. Replay and registration are atomic: no event is missed or duplicated. Listeners run on the writing
     * thread and must return quickly.
     *
     * @throws org.taskplan.server.core.ApiExceptions.GoneException when {@code fromRevision} is older than the
     *     retained history
     */
    Subscription watch(long fromRevision, Consumer<Event> listener);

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
