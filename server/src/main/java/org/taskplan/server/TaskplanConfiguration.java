package org.taskplan.server;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.time.Clock;
import java.time.Duration;
import java.util.UUID;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.DependsOn;
import org.taskplan.server.admission.AdmissionHook;
import org.taskplan.server.admission.AdmissionHookRegistry;
import org.taskplan.server.admission.CelExpressions;
import org.taskplan.server.admission.builtin.ArtifactContentHook;
import org.taskplan.server.admission.builtin.BindingOwnerHook;
import org.taskplan.server.admission.builtin.BuiltinAdmissionHooks;
import org.taskplan.server.admission.builtin.CloseReasonHook;
import org.taskplan.server.admission.builtin.CommentAuthorCheckHook;
import org.taskplan.server.admission.builtin.CommentTaskLabelHook;
import org.taskplan.server.admission.builtin.DagCycleCheckHook;
import org.taskplan.server.admission.builtin.LeaseHolderCheckHook;
import org.taskplan.server.admission.builtin.LeaseReadyCheckHook;
import org.taskplan.server.admission.builtin.LeaseStampHook;
import org.taskplan.server.admission.builtin.PrivilegedFieldsHook;
import org.taskplan.server.admission.builtin.ReferenceVisibilityHook;
import org.taskplan.server.admission.builtin.ReviewApprovalCheckHook;
import org.taskplan.server.admission.builtin.TaskContentCheckHook;
import org.taskplan.server.admission.builtin.TaskFieldLimitHook;
import org.taskplan.server.admission.builtin.TaskHolderCheckHook;
import org.taskplan.server.admission.builtin.TaskOutputRequiredHook;
import org.taskplan.server.admission.builtin.ViewQueryHook;
import org.taskplan.server.admission.builtin.WorkspaceUsageHook;
import org.taskplan.server.api.RequestSizeFilter;
import org.taskplan.server.api.ResourceController;
import org.taskplan.server.core.BlobCollector;
import org.taskplan.server.core.BlobStore;
import org.taskplan.server.core.ExpiryReaper;
import org.taskplan.server.core.IdGenerator;
import org.taskplan.server.core.IdempotencyCache;
import org.taskplan.server.core.IdempotencyRecords;
import org.taskplan.server.core.Plans;
import org.taskplan.server.core.Resource;
import org.taskplan.server.core.ResourceKey;
import org.taskplan.server.core.ResourceStore;
import org.taskplan.server.core.SharedSecrets;
import org.taskplan.server.core.TypeCatalog;
import org.taskplan.server.metrics.TaskplanMetrics;
import org.taskplan.server.openapi.OpenApiDocuments;
import org.taskplan.server.operators.client.ApiClient;
import org.taskplan.server.operators.client.InProcessApiClient;
import org.taskplan.server.operators.dag.DagValidatorOperator;
import org.taskplan.server.operators.gc.GarbageCollector;
import org.taskplan.server.operators.health.WorkspaceHealthOperator;
import org.taskplan.server.operators.pool.PoolOperator;
import org.taskplan.server.operators.ready.DagIndex;
import org.taskplan.server.operators.ready.ReadyLabelOperator;
import org.taskplan.server.operators.reconcile.LeaderElection;
import org.taskplan.server.operators.scheduler.SchedulerOperator;
import org.taskplan.server.operators.webhook.WebhookDispatcher;
import org.taskplan.server.security.Authorizer;
import org.taskplan.server.security.BuiltinRoles;
import org.taskplan.server.security.Principal;
import org.taskplan.server.store.file.FileBlobStore;
import org.taskplan.server.store.file.FileResourceStore;
import org.taskplan.server.store.pg.PgIdempotencyRecords;
import org.taskplan.server.store.pg.PgResourceStore;
import org.taskplan.server.store.pg.PgSharedSecrets;
import org.taskplan.server.watch.WatchHub;

/** Wires the generic core. The resource store is the file backend under {@code taskplan.data-dir}, or PostgreSQL. */
@Configuration(proxyBeanMethods = false)
class TaskplanConfiguration {

    @Bean
    Clock clock() {
        return Clock.systemUTC();
    }

    /** The file backend, closed with the context (its inferred {@code close} releases the directory lock). */
    @Bean
    @ConditionalOnProperty(prefix = "taskplan.store", name = "backend", havingValue = "file", matchIfMissing = true)
    ResourceStore fileResourceStore(Clock clock, TaskplanProperties properties) {
        TaskplanProperties.Store.FileBackend settings = properties.store().file();
        return new FileResourceStore(
                properties.dataDir(),
                clock,
                new FileResourceStore.Options(
                        settings.segmentBytes(),
                        settings.snapshotEveryWrites(),
                        settings.snapshotOnClose(),
                        settings.retainRevisions(),
                        settings.eventRetention(),
                        null));
    }

    /**
     * The PostgreSQL pool, closed after the store that uses it. The server does not use Boot's DataSource auto-configuration
     * (see pom.xml), so this is the only one.
     */
    @Bean(destroyMethod = "close")
    @ConditionalOnProperty(prefix = "taskplan.store", name = "backend", havingValue = "postgresql")
    HikariDataSource postgresDataSource(TaskplanProperties properties) {
        TaskplanProperties.Store.Postgres settings = properties.store().postgres();
        HikariConfig config = new HikariConfig();
        config.setJdbcUrl(settings.url());
        config.setUsername(settings.username());
        config.setPassword(settings.password());
        config.setPoolName("taskplan-store");
        return new HikariDataSource(config);
    }

    /**
     * The PostgreSQL backend: migrates the database, then compacts the events older than the retention on every instance.
     * Closed with the context, after the watch threads have stopped.
     */
    @Bean(destroyMethod = "close")
    @ConditionalOnProperty(prefix = "taskplan.store", name = "backend", havingValue = "postgresql")
    ResourceStore postgresResourceStore(HikariDataSource dataSource, Clock clock, TaskplanProperties properties) {
        PgResourceStore.migrate(dataSource);
        PgResourceStore store = new PgResourceStore(dataSource, clock);
        TaskplanProperties.Store.Postgres settings = properties.store().postgres();
        store.startCompaction(settings.eventRetention(), settings.retainRevisions(), settings.compactionInterval());
        return store;
    }

    /**
     * The type registry. Creates the root plan and creates or upgrades the built-in definitions, then loads the registry from the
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
                org.taskplan.server.core.BuiltinDefinitions.createOrUpgrade(store, definition);
            }
        } catch (IOException e) {
            throw new UncheckedIOException("cannot read the built-in type definitions", e);
        }
        // the built-in roles and the bootstrap admin binding (PRD.md, Built-in roles)
        BuiltinRoles.seed(store, clock);
        // the built-in admission hooks as admission-hook resources in the root plan (PRD.md, Admission hooks)
        BuiltinAdmissionHooks.seed(store, clock);
        TypeCatalog catalog = new TypeCatalog(store);
        // the store indexes the declared fields and references of each type, following every type change
        catalog.addListener(change -> {
            if (change.removed()) {
                store.dropIndexes(change.name());
            } else {
                store.declareIndexes(change.definition());
            }
        });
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

    /**
     * The built-in garbage collector (PRD.md, Garbage collection): deletes dependents of removed owners and detaches
     * orphans. Runs as the {@code garbage-collector} system principal through the in-process client. Stopped with the context.
     */
    @Bean
    GarbageCollector garbageCollector(
            ResourceStore store,
            Plans plans,
            TypeCatalog types,
            ResourceController controller,
            WatchHub hub,
            Authorizer authorizer) {
        ApiClient api = new InProcessApiClient(
                controller, hub, authorizer, types, plans, Principal.system(BuiltinRoles.GARBAGE_COLLECTOR));
        GarbageCollector collector = new GarbageCollector(store, plans, types, api);
        collector.start(Duration.ofSeconds(5));
        return collector;
    }

    /**
     * The in-memory task graph and lease index shared by the built-in operators (PRD-technical.md, Operators and runner).
     * Filled by the ready-label operator's informers.
     */
    @Bean
    DagIndex dagIndex() {
        return new DagIndex();
    }

    /**
     * The built-in ready-label operator (PRD.md, Ready): maintains {@code labels.ready} on tasks. Runs as the
     * {@code ready-operator} system principal, and leads through the lease {@code operator.ready} in the root plan, so
     * several replicas can run it. Not started here: {@link #dagValidatorOperator} starts it after registering its own
     * handler on the task informer. Stopped with the context.
     */
    @Bean
    ReadyLabelOperator readyLabelOperator(
            DagIndex index,
            ResourceController controller,
            WatchHub hub,
            Authorizer authorizer,
            TypeCatalog types,
            Plans plans,
            Clock clock,
            TaskplanMetrics metrics) {
        ApiClient api = new InProcessApiClient(
                controller, hub, authorizer, types, plans, Principal.system(BuiltinRoles.READY_OPERATOR));
        LeaderElection election = new LeaderElection(
                api,
                TypeCatalog.ROOT_PLAN,
                ReadyLabelOperator.NAME,
                UUID.randomUUID().toString(),
                Duration.ofSeconds(30),
                clock);
        return new ReadyLabelOperator(api, index, clock, election, metrics);
    }

    /**
     * The built-in DAG validator (PRD.md, Built-in operators): labels {@code dagError} on tasks with a dangling reference or a
     * cycle. Runs as the {@code system:dag} principal, leads through the lease {@code operator.dag}, and shares the ready
     * operator's task informer and DAG index. Starts both operators: the validator must register its handler before the
     * informer starts. Stopped with the context.
     */
    @Bean
    DagValidatorOperator dagValidatorOperator(
            DagIndex index,
            ReadyLabelOperator readyLabelOperator,
            ResourceController controller,
            WatchHub hub,
            Authorizer authorizer,
            TypeCatalog types,
            Plans plans,
            Clock clock,
            TaskplanMetrics metrics) {
        ApiClient api = new InProcessApiClient(
                controller, hub, authorizer, types, plans, Principal.system(BuiltinRoles.DAG_OPERATOR));
        LeaderElection election = new LeaderElection(
                api,
                TypeCatalog.ROOT_PLAN,
                DagValidatorOperator.NAME,
                UUID.randomUUID().toString(),
                Duration.ofSeconds(30),
                clock);
        DagValidatorOperator validator =
                new DagValidatorOperator(api, index, readyLabelOperator.tasks(), clock, election, metrics);
        readyLabelOperator.start();
        validator.start();
        return validator;
    }

    /**
     * The built-in scheduler (PRD.md, Scheduling cycle): binds ready push tasks to idle workspaces. Runs as the
     * {@code system:scheduler} principal, leads through the lease {@code operator.scheduler}, and runs a cycle every
     * five seconds. Stopped with the context.
     */
    @Bean
    SchedulerOperator schedulerOperator(
            ResourceController controller,
            WatchHub hub,
            Authorizer authorizer,
            TypeCatalog types,
            Plans plans,
            Clock clock) {
        ApiClient api = new InProcessApiClient(
                controller, hub, authorizer, types, plans, Principal.system(BuiltinRoles.SCHEDULER));
        LeaderElection election = new LeaderElection(
                api,
                TypeCatalog.ROOT_PLAN,
                SchedulerOperator.NAME,
                UUID.randomUUID().toString(),
                Duration.ofSeconds(30),
                clock);
        SchedulerOperator scheduler = new SchedulerOperator(api, clock, election, Duration.ofSeconds(5));
        scheduler.start();
        return scheduler;
    }

    /**
     * The built-in workspace health operator (PRD.md, Scheduling): marks the workspaces of lost runners, or with repeated
     * failures, broken and requeues their tasks. Runs as the {@code system:workspace-health} principal, leads through the
     * lease {@code operator.workspace-health}, and runs a cycle every five seconds. Stopped with the context.
     */
    @Bean
    WorkspaceHealthOperator workspaceHealthOperator(
            ResourceController controller,
            WatchHub hub,
            Authorizer authorizer,
            TypeCatalog types,
            Plans plans,
            Clock clock) {
        ApiClient api = new InProcessApiClient(
                controller, hub, authorizer, types, plans, Principal.system(BuiltinRoles.WORKSPACE_HEALTH_OPERATOR));
        LeaderElection election = new LeaderElection(
                api,
                TypeCatalog.ROOT_PLAN,
                WorkspaceHealthOperator.NAME,
                UUID.randomUUID().toString(),
                Duration.ofSeconds(30),
                clock);
        WorkspaceHealthOperator health = new WorkspaceHealthOperator(api, clock, election, Duration.ofSeconds(5));
        health.start();
        return health;
    }

    /**
     * The built-in pool operator (PRD.md, Pool operator): keeps the workspaces of each workspace-pool between its bounds,
     * scaled to the idle workspaces and the pending demand, and replaces the out-of-date ones. Runs as the {@code system:pool}
     * principal, leads through the lease {@code operator.pool}, and runs a cycle every five seconds. Stopped with the context.
     */
    @Bean
    PoolOperator poolOperator(
            ResourceController controller,
            WatchHub hub,
            Authorizer authorizer,
            TypeCatalog types,
            Plans plans,
            Clock clock) {
        ApiClient api = new InProcessApiClient(
                controller, hub, authorizer, types, plans, Principal.system(BuiltinRoles.POOL_OPERATOR));
        LeaderElection election = new LeaderElection(
                api,
                TypeCatalog.ROOT_PLAN,
                PoolOperator.NAME,
                UUID.randomUUID().toString(),
                Duration.ofSeconds(30),
                clock);
        PoolOperator pool = new PoolOperator(api, clock, election, Duration.ofSeconds(5));
        pool.start();
        return pool;
    }

    /**
     * The built-in webhook dispatcher (PRD.md, D13): delivers the changes of the active {@code webhook-subscription} resources
     * to their URLs, at least once and in order, from a cursor kept in each subscription. Runs as the {@code system:webhook}
     * principal, leads through the lease {@code operator.webhook}, and runs a cycle every second. Stopped with the context.
     */
    @Bean
    WebhookDispatcher webhookDispatcher(
            ResourceController controller,
            WatchHub hub,
            Authorizer authorizer,
            TypeCatalog types,
            Plans plans,
            Clock clock) {
        ApiClient api = new InProcessApiClient(
                controller, hub, authorizer, types, plans, Principal.system(BuiltinRoles.WEBHOOK_OPERATOR));
        LeaderElection election = new LeaderElection(
                api,
                TypeCatalog.ROOT_PLAN,
                WebhookDispatcher.NAME,
                UUID.randomUUID().toString(),
                Duration.ofSeconds(30),
                clock);
        WebhookDispatcher dispatcher = new WebhookDispatcher(
                api, clock, election, Duration.ofSeconds(1), WebhookDispatcher.defaultHttpClient());
        dispatcher.start();
        return dispatcher;
    }

    /** The watch engine: follows the store and serves watches (see taskplan-rxz.8). Closed with the context. */
    @Bean
    WatchHub watchHub(ResourceStore store, TaskplanProperties properties) {
        return new WatchHub(store, properties.watch().ringCapacity());
    }

    /**
     * Remembers creates that carried an Idempotency-Key for 24 hours (PRD-technical.md, Ids). With the file backend the
     * records are kept in {@code idempotency.jsonl} under the data dir, so they survive a restart.
     */
    @Bean
    @ConditionalOnProperty(prefix = "taskplan.store", name = "backend", havingValue = "file", matchIfMissing = true)
    IdempotencyRecords idempotencyCache(Clock clock, TaskplanProperties properties) {
        return new IdempotencyCache(
                clock, IdempotencyCache.DEFAULT_TTL, properties.dataDir().resolve(IdempotencyCache.FILE_NAME));
    }

    /** The idempotency records of the PostgreSQL backend, shared by the instances. */
    @Bean
    @ConditionalOnProperty(prefix = "taskplan.store", name = "backend", havingValue = "postgresql")
    @DependsOn("postgresResourceStore") // which migrates the database
    IdempotencyRecords postgresIdempotencyRecords(HikariDataSource dataSource, Clock clock) {
        return new PgIdempotencyRecords(
                dataSource, clock, IdempotencyCache.DEFAULT_TTL, PgIdempotencyRecords.PENDING_TIMEOUT);
    }

    /** The secrets the instances of the PostgreSQL backend share; the file backend keeps its own in the data dir. */
    @Bean
    @ConditionalOnProperty(prefix = "taskplan.store", name = "backend", havingValue = "postgresql")
    @DependsOn("postgresResourceStore")
    SharedSecrets postgresSharedSecrets(HikariDataSource dataSource) {
        return new PgSharedSecrets(dataSource);
    }

    /**
     * The admission hooks of the write path (PRD.md, Admission hooks). Hooks are {@code admission-hook} resources; every
     * {@link AdmissionHook} bean is an in-process implementation that a resource can name with {@code builtin}.
     */
    @Bean
    AdmissionHook closeReasonHook() {
        return new CloseReasonHook();
    }

    /** Rejects a task write whose blockedBy or parent would close a cycle, read from the store. */
    @Bean
    AdmissionHook dagCycleCheckHook(ResourceStore store) {
        return new DagCycleCheckHook(store);
    }

    /** Caps every request body (PRD.md, Limits). */
    @Bean
    RequestSizeFilter requestSizeFilter() {
        return new RequestSizeFilter();
    }

    @Bean
    AdmissionHook taskFieldLimitHook(ResourceStore store, Authorizer authorizer) {
        return new TaskFieldLimitHook(store, authorizer);
    }

    @Bean
    AdmissionHook taskContentCheckHook() {
        return new TaskContentCheckHook();
    }

    @Bean
    AdmissionHook taskOutputRequiredHook() {
        return new TaskOutputRequiredHook();
    }

    @Bean
    AdmissionHook referenceVisibilityHook(TypeCatalog types, Plans plans) {
        return new ReferenceVisibilityHook(types, plans);
    }

    @Bean
    AdmissionHook viewQueryHook(TypeCatalog types) {
        return new ViewQueryHook(types);
    }

    @Bean
    AdmissionHook privilegedFieldsHook(Authorizer authorizer) {
        return new PrivilegedFieldsHook(authorizer);
    }

    @Bean
    AdmissionHook reviewApprovalCheckHook(Authorizer authorizer) {
        return new ReviewApprovalCheckHook(authorizer);
    }

    @Bean
    AdmissionHook commentTaskLabelHook() {
        return new CommentTaskLabelHook();
    }

    @Bean
    AdmissionHook commentAuthorCheckHook(Authorizer authorizer) {
        return new CommentAuthorCheckHook(authorizer);
    }

    @Bean
    AdmissionHook leaseStampHook(Clock clock, TaskplanProperties properties) {
        return new LeaseStampHook(
                clock, properties.lease().defaultTtl(), properties.lease().maxTtl());
    }

    @Bean
    AdmissionHook leaseHolderCheckHook(Authorizer authorizer) {
        return new LeaseHolderCheckHook(authorizer);
    }

    /** Refuses a task claim unless the task is ready in the ready operator's DAG index (decision taskplan-hde.13). */
    @Bean
    AdmissionHook leaseReadyCheckHook(DagIndex index, ResourceStore store, Clock clock, Authorizer authorizer) {
        return new LeaseReadyCheckHook(index, store, clock, authorizer);
    }

    @Bean
    AdmissionHook taskHolderCheckHook(ResourceStore store, Authorizer authorizer) {
        return new TaskHolderCheckHook(store, authorizer);
    }

    @Bean
    AdmissionHook bindingOwnerHook(ResourceStore store, Authorizer authorizer) {
        return new BindingOwnerHook(store, authorizer);
    }

    /** Artifact blobs are files of the data directory; the postgresql backend, shared by instances, keeps none. */
    @Bean
    BlobStore blobStore(TaskplanProperties properties) {
        return properties.store().backend() == TaskplanProperties.Store.Backend.FILE
                ? new FileBlobStore(
                        properties.dataDir().resolve("artifacts"),
                        properties.artifact().maxSize().toBytes())
                : BlobStore.NONE;
    }

    @Bean(destroyMethod = "close")
    BlobCollector blobCollector(ResourceStore store, BlobStore blobs, Clock clock) {
        BlobCollector collector = new BlobCollector(store, blobs, clock);
        collector.start(Duration.ofHours(1));
        return collector;
    }

    @Bean
    AdmissionHook artifactContentHook(BlobStore blobs, TaskplanProperties properties) {
        return new ArtifactContentHook(blobs, properties.artifact().maxInline().toBytes());
    }

    @Bean
    AdmissionHook workspaceUsageHook() {
        return new WorkspaceUsageHook();
    }

    @Bean
    AdmissionHookRegistry admissionHookRegistry(
            ResourceStore store,
            ObjectProvider<AdmissionHook> builtins,
            TaskplanProperties properties,
            TaskplanMetrics metrics) {
        return new AdmissionHookRegistry(
                store,
                builtins.orderedStream().toList(),
                new CelExpressions(properties.admission().cel().costLimit()),
                metrics);
    }

    @Bean
    IdGenerator idGenerator(ResourceStore store, Clock clock, TaskplanProperties properties) {
        return new IdGenerator(store, clock, properties.ids().timezone());
    }
}
