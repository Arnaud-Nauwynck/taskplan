package org.taskplan.server.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.taskplan.server.store.file.FileBlobStore;
import org.taskplan.server.store.memory.InMemoryResourceStore;

/** The sweep of abandoned uploads, and the size cap of a blob. */
class BlobCollectorTest {

    @TempDir
    Path directory;

    @Test
    void anUploadWithoutArtifactIsSweptOnlyOnceItIsOld() {
        FileBlobStore blobs = new FileBlobStore(directory, 100);
        String ref = blobs.create("p", new byte[] {1});
        Clock now = Clock.systemUTC();
        Clock later = Clock.offset(now, BlobCollector.ORPHAN_AGE.plus(Duration.ofMinutes(1)));

        InMemoryResourceStore store = new InMemoryResourceStore(now);
        try (BlobCollector early = new BlobCollector(store, blobs, now);
                BlobCollector late = new BlobCollector(store, blobs, later)) {
            early.sweep();
            assertThat(directory.resolve(ref)).exists();
            late.sweep();
        }

        assertThat(directory).isEmptyDirectory();
    }

    @Test
    void anUploadStopsAtTheSizeCap() {
        FileBlobStore blobs = new FileBlobStore(directory, 3);
        String ref = blobs.create("p", new byte[] {1, 2});

        assertThatThrownBy(() -> blobs.append(ref, "p", 2, new byte[] {3, 4}))
                .isInstanceOf(ApiExceptions.PayloadTooLargeException.class);
        assertThat(blobs.seal(ref, "p"))
                .hasValueSatisfying(blob -> assertThat(blob.size()).isEqualTo(2));
    }
}
