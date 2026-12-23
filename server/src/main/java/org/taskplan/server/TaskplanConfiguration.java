package org.taskplan.server;

import java.time.Clock;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.taskplan.server.core.IdGenerator;
import org.taskplan.server.core.ResourceStore;
import org.taskplan.server.store.memory.InMemoryResourceStore;

/** Wires the generic core. The in-memory store is replaced by the file backend once it exists (taskplan-rxz.10). */
@Configuration(proxyBeanMethods = false)
class TaskplanConfiguration {

    @Bean
    Clock clock() {
        return Clock.systemUTC();
    }

    @Bean
    ResourceStore resourceStore(Clock clock) {
        return new InMemoryResourceStore(clock);
    }

    @Bean
    IdGenerator idGenerator(ResourceStore store, Clock clock, TaskplanProperties properties) {
        return new IdGenerator(store, clock, properties.ids().timezone());
    }
}
