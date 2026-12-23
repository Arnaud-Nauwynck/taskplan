package org.taskplan.server.store.memory;

import java.time.Clock;
import org.taskplan.server.core.ResourceStore;
import org.taskplan.server.store.ResourceStoreConcurrencyContract;

class InMemoryResourceStoreConcurrencyTest extends ResourceStoreConcurrencyContract {

    @Override
    protected ResourceStore newStore(Clock clock) {
        return new InMemoryResourceStore(clock);
    }
}
