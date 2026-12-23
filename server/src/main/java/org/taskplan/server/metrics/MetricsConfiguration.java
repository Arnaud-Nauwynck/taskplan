package org.taskplan.server.metrics;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.binder.MeterBinder;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.taskplan.server.core.ListQuery;
import org.taskplan.server.core.ResourceStore;
import org.taskplan.server.watch.WatchHub;

/**
 * Wires the Micrometer meters (see {@link TaskplanMetrics}). The Prometheus registry comes from Spring Boot's actuator; these
 * beans only register the server's own meters in it.
 */
@Configuration(proxyBeanMethods = false)
class MetricsConfiguration {

    @Bean
    TaskplanMetrics taskplanMetrics(MeterRegistry registry) {
        return new TaskplanMetrics(registry);
    }

    /**
     * Follows the store from its current revision, feeding {@link ResourceMetrics}. Closed with the context.
     */
    @Bean(destroyMethod = "close")
    ResourceStore.Subscription resourceMetricsSubscription(ResourceStore store, TaskplanMetrics metrics) {
        ResourceMetrics resources = new ResourceMetrics(metrics);
        return store.watch(
                store.currentRevision(),
                resources,
                compacted -> resources.recountWorkspaces(
                        store.list(ListQuery.all("workspace")).items()));
    }

    /** The watch gauges: open watch streams and the latest revision. */
    @Bean
    MeterBinder watchMeters(WatchHub hub) {
        return registry -> {
            Gauge.builder("taskplan.watch.subscribers", hub, WatchHub::subscriberCount)
                    .description("open watch streams")
                    .register(registry);
            Gauge.builder("taskplan.revision.latest", hub, WatchHub::latestRevision)
                    .description("revision of the last committed write")
                    .register(registry);
        };
    }
}
