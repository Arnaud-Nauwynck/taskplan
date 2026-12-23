package org.taskplan.server.store.file;

import java.nio.file.Path;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.io.TempDir;
import org.taskplan.server.core.ResourceStore;
import org.taskplan.server.store.ResourceStoreContract;

class FileResourceStoreTest extends ResourceStoreContract {

    @TempDir
    Path dir;

    private final List<FileResourceStore> opened = new ArrayList<>();

    @Override
    protected ResourceStore newStore(Clock clock) {
        FileResourceStore store = new FileResourceStore(dir, clock);
        opened.add(store);
        return store;
    }

    @AfterEach
    void closeStores() {
        opened.forEach(FileResourceStore::close);
    }
}
