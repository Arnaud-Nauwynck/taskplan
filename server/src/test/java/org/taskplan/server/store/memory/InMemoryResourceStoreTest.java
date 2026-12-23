package org.taskplan.server.store.memory;

import java.time.Clock;
import org.taskplan.server.core.ResourceStore;
import org.taskplan.server.store.ResourceStoreContract;

class InMemoryResourceStoreTest extends ResourceStoreContract {

    @Override
    protected ResourceStore newStore(Clock clock) {
        return new InMemoryResourceStore(clock);
    }
}
