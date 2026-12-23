package org.taskplan.server.store.file;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.taskplan.server.core.AuditQuery;
import org.taskplan.server.core.AuditRecord;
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

    @Test
    void auditRecordsSurviveReopenWithTheirRevisions() {
        FileResourceStore first = new FileResourceStore(dir, Clock.systemUTC());
        first.create(res("task", "proj", "t1", "{\"title\":\"a\"}"));
        first.create(res("task", "proj", "t2", "{}"));
        first.close();

        FileResourceStore second = new FileResourceStore(dir, Clock.systemUTC());
        opened.add(second);
        List<AuditRecord> records = second.audit(new AuditQuery(null, null, null, null, null, 10, null))
                .items();
        assertThat(records).extracting(AuditRecord::revision).containsExactly(1L, 2L);
        assertThat(records).extracting(AuditRecord::id).containsExactly("t1", "t2");
    }

    @AfterEach
    void closeStores() {
        opened.forEach(FileResourceStore::close);
    }
}
