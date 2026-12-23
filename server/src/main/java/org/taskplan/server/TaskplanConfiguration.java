package org.taskplan.server;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.time.Clock;
import java.time.Duration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.taskplan.server.core.ExpiryReaper;
import org.taskplan.server.core.IdGenerator;
import org.taskplan.server.core.IdempotencyCache;
import org.taskplan.server.core.Plans;
import org.taskplan.server.core.Resource;
import org.taskplan.server.core.ResourceKey;
import org.taskplan.server.core.ResourceStore;
import org.taskplan.server.core.TypeCatalog;
import org.taskplan.server.openapi.OpenApiDocuments;
import org.taskplan.server.store.file.FileResourceStore;
import org.taskplan.server.watch.WatchHub;

/** Wires the generic core. The resource store is the file backend under {@code taskplan.data-dir}. */
@Configuration(proxyBeanMethods = false)
class TaskplanConfiguration {

    @Bean
    Clock clock() {
        return Clock.systemUTC();
    }

    /** The file backend, closed with the context (its inferred {@code close} releases the directory lock). */
    @Bean
    ResourceStore resourceStore(Clock clock, TaskplanProperties properties) {
        return new FileResourceStore(properties.dataDir(), clock);
    }

    /**
     * The type registry. Creates the root plan and the missing built-in definitions, then loads the registry from the
     * store, so it starts with every type and keeps following writes to type resources.
     */
    @Bean
    TypeCatalog typeCatalog(ResourceStore store, Clock clock) {
        ResourceKey rootKey = ResourceKey.of(BuiltinTypes.rootPlan(clock));
        if (store.get(rootKey).isEmpty()) {
            store.create(BuiltinTypes.rootPlan(clock));
        }
        try {
            for (Resource definition : BuiltinTypes.load(clock)) {
                if (store.get(ResourceKey.of(definition)).isEmpty()) {
                    store.create(definition);
                }
            }
        } catch (IOException e) {
            throw new UncheckedIOException("cannot read the built-in type definitions", e);
        }
        TypeCatalog catalog = new TypeCatalog(store);
        catalog.load();
        return catalog;
    }

    @Bean
    Plans plans(ResourceStore store, TypeCatalog types) {
        return new Plans(store, types);
    }

    @Bean
    OpenApiDocuments openApiDocuments(TypeCatalog types) {
        return new OpenApiDocuments(types);
    }

    /** Removes expired resources every second (PRD-technical.md, Leases and expiry). Stopped with the context. */
    @Bean
    ExpiryReaper expiryReaper(ResourceStore store) {
        ExpiryReaper reaper = new ExpiryReaper(store);
        reaper.start(Duration.ofSeconds(1));
        return reaper;
    }

    /** The watch engine: follows the store and serves watches (see taskplan-rxz.8). Closed with the context. */
    @Bean
    WatchHub watchHub(ResourceStore store, TaskplanProperties properties) {
        return new WatchHub(store, properties.watch().ringCapacity());
    }

    /** Remembers creates that carried an Idempotency-Key for 24 hours (PRD-technical.md, Ids). */
    @Bean
    IdempotencyCache idempotencyCache(Clock clock) {
        return new IdempotencyCache(clock, IdempotencyCache.DEFAULT_TTL);
    }

    @Bean
    IdGenerator idGenerator(ResourceStore store, Clock clock, TaskplanProperties properties) {
        return new IdGenerator(store, clock, properties.ids().timezone());
    }
}
