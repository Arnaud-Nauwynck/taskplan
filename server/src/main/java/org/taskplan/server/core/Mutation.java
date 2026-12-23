package org.taskplan.server.core;

/**
 * One write within an atomic batch. A batch commits all of its mutations or none (transactional outbox: each write
 * and its event are committed together).
 */
public sealed interface Mutation permits Mutation.Create, Mutation.Update, Mutation.Delete, Mutation.Expire {

    /**
     * Creates a resource. Fails with AlreadyExists when a non-expired resource has the same key. An expired resource
     * with the same key is replaced.
     *
     * @param resource the document; its {@code version} is ignored and assigned by the store
     */
    record Create(Resource resource) implements Mutation {}

    /**
     * Replaces a resource.
     *
     * @param resource the new document; its {@code version} is assigned by the store
     * @param expectedVersion the version the caller read, or null to skip the check
     */
    record Update(Resource resource, Long expectedVersion) implements Mutation {}

    /**
     * Deletes a resource.
     *
     * @param key the resource
     * @param expectedVersion the version the caller read, or null to skip the check
     */
    record Delete(ResourceKey key, Long expectedVersion) implements Mutation {}

    /**
     * Removes a resource whose {@code expireTime} has passed. Only the reaper uses it: a client delete of an expired
     * resource is absent (404). It fails when the resource is not expired at the store's time, or its version differs.
     *
     * @param key the resource
     * @param expectedVersion the version the reaper read
     */
    record Expire(ResourceKey key, long expectedVersion) implements Mutation {}
}
