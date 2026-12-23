package org.taskplan.server.store.tck;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.io.TempDir;
import org.taskplan.server.core.ResourceStore;
import org.taskplan.server.store.ResourceStoreContract;
import org.taskplan.server.store.file.FileResourceStore;

/** Runs the shared {@link ResourceStoreContract} suite against the file backend, from outside the server module. */
class FileResourceStoreContractTest extends ResourceStoreContract {

    @TempDir
    Path dir;

    private final List<FileResourceStore> opened = new ArrayList<>();

    @Override
    protected ResourceStore newStore(Clock clock) {
        try {
            // Each store gets its own data directory so that it starts empty.
            Path runDir = Files.createTempDirectory(dir, "run-");
            FileResourceStore store = new FileResourceStore(runDir, clock);
            opened.add(store);
            return store;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    @AfterEach
    void closeStores() {
        opened.forEach(FileResourceStore::close);
    }
}
