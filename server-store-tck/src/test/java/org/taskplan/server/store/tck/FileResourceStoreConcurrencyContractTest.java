package org.taskplan.server.store.tck;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import org.junit.jupiter.api.io.TempDir;
import org.taskplan.server.core.ResourceStore;
import org.taskplan.server.store.ResourceStoreConcurrencyContract;
import org.taskplan.server.store.file.FileResourceStore;

/**
 * Runs the shared {@link ResourceStoreConcurrencyContract} suite against the file backend, from outside the server
 * module.
 */
class FileResourceStoreConcurrencyContractTest extends ResourceStoreConcurrencyContract {

    @TempDir
    Path dir;

    /** Each run gets its own data directory so that it starts from an empty store. */
    @Override
    protected ResourceStore newStore(Clock clock) {
        try {
            Path runDir = Files.createTempDirectory(dir, "run-");
            return new FileResourceStore(runDir, clock);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    @Override
    protected void release(ResourceStore store) {
        ((FileResourceStore) store).close();
    }
}
