package org.taskplan.server.core;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.NoSuchFileException;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

/**
 * Artifact content kept outside the resource log (PRD.md, Built-in type: artifact). A blob is uploaded in pieces, then
 * sealed by the create of the artifact whose {@code contentRef} names it; a sealed blob never changes. A blob belongs to
 * the plan it was uploaded to.
 */
public interface BlobStore {

    /** The store of a backend that keeps no blobs: {@link #enabled} is false and there is nothing in it. */
    BlobStore NONE = new BlobStore() {
        @Override
        public boolean enabled() {
            return false;
        }

        @Override
        public String create(String plan, byte[] content) {
            throw unsupported();
        }

        @Override
        public long append(String ref, String plan, long offset, byte[] content) {
            throw unsupported();
        }

        @Override
        public Optional<Sealed> seal(String ref, String plan) {
            return Optional.empty();
        }

        @Override
        public InputStream open(String ref) throws IOException {
            throw new NoSuchFileException(ref);
        }

        @Override
        public void delete(String ref) {}

        @Override
        public List<String> modifiedBefore(Instant time) {
            return List.of();
        }

        private ApiExceptions.NotFoundException unsupported() {
            return new ApiExceptions.NotFoundException("this server keeps no artifact blobs", "artifact/uploads");
        }
    };

    /** Size in bytes and hex SHA-256 of a sealed blob. */
    record Sealed(long size, String sha256) {}

    /** Whether blobs can be stored. */
    boolean enabled();

    /** Starts a blob of {@code plan} with its first bytes (possibly none) and returns its reference. */
    String create(String plan, byte[] content);

    /**
     * Appends to an unsealed blob.
     *
     * @param offset the size the caller believes the blob has
     * @return the new size
     * @throws ApiExceptions.NotFoundException no such blob in {@code plan}
     * @throws ApiExceptions.VersionConflictException the blob is sealed or {@code offset} is not its size
     * @throws ApiExceptions.PayloadTooLargeException the blob would exceed the size cap
     */
    long append(String ref, String plan, long offset, byte[] content);

    /** Makes the blob durable and immutable; empty when {@code plan} has no such blob. Repeatable. */
    Optional<Sealed> seal(String ref, String plan);

    /** The content of a blob. */
    InputStream open(String ref) throws IOException;

    /** Removes a blob; absent is fine. */
    void delete(String ref);

    /** The blobs last written or sealed before {@code time}. */
    List<String> modifiedBefore(Instant time);
}
