package org.taskplan.server.api;

import static org.taskplan.server.api.OwnershipRules.checkFinalizersAllowed;
import static org.taskplan.server.api.RequestBodies.textOf;
import static org.taskplan.server.api.WriteAdmission.labelsOf;
import static org.taskplan.server.api.WriteAdmission.orEmpty;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import org.taskplan.server.admission.AdmissionHookRegistry;
import org.taskplan.server.admission.AdmissionRequest;
import org.taskplan.server.api.WriteAdmission.Admitted;
import org.taskplan.server.core.ApiExceptions.ForbiddenException;
import org.taskplan.server.core.ApiExceptions.IdempotencyMismatchException;
import org.taskplan.server.core.ApiExceptions.InvalidException;
import org.taskplan.server.core.ApiExceptions.NotFoundException;
import org.taskplan.server.core.ApiExceptions.PlanNotEmptyException;
import org.taskplan.server.core.ApiExceptions.VersionConflictException;
import org.taskplan.server.core.IdGenerator;
import org.taskplan.server.core.IdempotencyCache;
import org.taskplan.server.core.IdempotencyRecords;
import org.taskplan.server.core.ListQuery;
import org.taskplan.server.core.MergePatch;
import org.taskplan.server.core.Mutation;
import org.taskplan.server.core.OwnerReference;
import org.taskplan.server.core.PlanPath;
import org.taskplan.server.core.Plans;
import org.taskplan.server.core.Resource;
import org.taskplan.server.core.ResourceCodec;
import org.taskplan.server.core.ResourceKey;
import org.taskplan.server.core.ResourceNames;
import org.taskplan.server.core.ResourceStore;
import org.taskplan.server.core.TemporalFields;
import org.taskplan.server.core.TypeCatalog;
import org.taskplan.server.core.TypeDefinition;
import org.taskplan.server.core.TypeDefinition.IdStrategy;
import org.taskplan.server.operators.webhook.WebhookSubscriptions;
import org.taskplan.server.security.ApiKeys;
import org.taskplan.server.security.Authorizer;
import org.taskplan.server.security.Principal;
import org.taskplan.server.security.Principals;
import org.taskplan.server.security.Verb;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * Create, replace, merge-patch and delete of any resource type and of plans: authorization, validation, admission and the commit. It
 * knows nothing of HTTP responses; {@link ResourceController} builds them.
 */
final class ResourceWriteService {

    /** Attempts of an unconditional merge-patch or delete before it reports a conflict. */
    static final int MAX_WRITE_ATTEMPTS = 10;

    private static final String WORKSPACE_TYPE = "workspace";
    private static final String TASKRUN_TYPE = "taskrun";
    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    /** A created resource, with the secret of a new api-key (null for other types, replays and dry runs). */
    record Created(Resource resource, String secret) {}

    /** The outcome of a delete: {@code pending} when the object stays until its finalizers are gone. */
    record Deleted(Resource resource, boolean pending) {}

    private final ResourceStore store;
    private final IdGenerator ids;
    private final TypeCatalog types;
    private final Plans plans;
    private final Clock clock;
    private final IdempotencyRecords idempotency;
    private final ApiKeys apiKeys;
    private final Authorizer authorizer;
    private final WriteAdmission admission;
    private final OwnershipRules ownership;
    private final BusyWorkspaceCheck busyWorkspace;

    ResourceWriteService(
            ResourceStore store,
            IdGenerator ids,
            TypeCatalog types,
            Plans plans,
            Clock clock,
            IdempotencyRecords idempotency,
            AdmissionHookRegistry hooks,
            ApiKeys apiKeys,
            Authorizer authorizer) {
        this.store = store;
        this.ids = ids;
        this.types = types;
        this.plans = plans;
        this.clock = clock;
        this.idempotency = idempotency;
        this.apiKeys = apiKeys;
        this.authorizer = authorizer;
        this.admission = new WriteAdmission(hooks);
        this.ownership = new OwnershipRules(plans, authorizer);
        this.busyWorkspace = new BusyWorkspaceCheck(store, authorizer, clock);
    }

    Created create(String plan, String type, String idempotencyKey, boolean dryRun, byte[] body) {
        ResourceNames.checkPlan(plan);
        TypeDefinition definition = QueryRules.definitionFor(types, plan, type);
        authorizer.checkWrite(type, Verb.CREATE);
        plans.requireExists(plan);
        plans.requireNotTerminating(plan);
        ObjectNode node = RequestBodies.parseObject(body);
        authorizer.checkResource(type, Verb.CREATE, plan, null, node, true);
        return idempotent(
                plan, type, idempotencyKey, dryRun, node, () -> createResource(plan, type, definition, node, dryRun));
    }

    /**
     * Creates a plan (PRD.md, Built-in type: plan). The body carries the id as a dotted path; its parent must already
     * exist, a top-level plan has no parent to check. A plan is not a registered type, so it has no schema; everything
     * else is as for any resource.
     */
    Created createPlan(String idempotencyKey, boolean dryRun, byte[] body) {
        authorizer.checkWrite(Plans.TYPE, Verb.CREATE);
        ObjectNode node = RequestBodies.parseObject(body);
        JsonNode requested = node.get("id");
        if (requested == null || !requested.isString()) {
            throw new InvalidException("a plan needs a string id: its dotted path");
        }
        String id = ResourceNames.checkPlan(requested.stringValue());
        PlanPath.parent(id).ifPresent(plans::requireExists);
        plans.requireNotTerminating(id);
        return idempotent(id, Plans.TYPE, idempotencyKey, dryRun, node, () -> createPlanResource(id, node, dryRun));
    }

    /**
     * Runs {@code create} once per idempotency key: a repeat of the same request returns the first result. The
     * fingerprint is taken from {@code node} before {@code create} consumes it.
     */
    private Created idempotent(
            String plan,
            String type,
            String idempotencyKey,
            boolean dryRun,
            ObjectNode node,
            Supplier<Created> create) {
        // A dry run persists nothing, so it is not recorded under the idempotency key either.
        if (idempotencyKey == null || dryRun) {
            return create.get();
        }
        String key = checkIdempotencyKey(idempotencyKey);
        String fingerprint = IdempotencyCache.fingerprint(plan, type, node.toString());
        String scope = RequestActor.impersonating()
                ? RequestActor.authenticated() + " as " + RequestActor.actor()
                : RequestActor.actor();
        // Held across check and create, so two concurrent requests with one key cannot both create.
        try (IdempotencyRecords.Reservation reservation = idempotency.reserve(scope, key)) {
            Optional<IdempotencyCache.Entry> first = reservation.first();
            if (first.isPresent()) {
                if (!first.get().fingerprint().equals(fingerprint)) {
                    throw new IdempotencyMismatchException(key);
                }
                // The secret of an api-key is not kept, so a replay returns the key without it.
                return new Created(first.get().resource(), null);
            }
            Created created = create.get();
            reservation.record(fingerprint, created.resource());
            return created;
        }
    }

    private static String checkIdempotencyKey(String key) {
        if (key.isBlank() || key.length() > IdempotencyCache.MAX_KEY_LENGTH) {
            throw new InvalidException(
                    "Idempotency-Key must be 1 to " + IdempotencyCache.MAX_KEY_LENGTH + " characters");
        }
        return key;
    }

    /**
     * Validates, admits and stores a new resource from a parsed create body; {@code node} is consumed. A dry run returns
     * the admitted resource without storing it.
     */
    private Created createResource(
            String plan, String type, TypeDefinition definition, ObjectNode node, boolean dryRun) {
        IdStrategy strategy = definition.idStrategy();
        String requestedId = null;
        if (strategy == IdStrategy.NAME) {
            JsonNode requested = node.remove("id");
            if (requested == null || !requested.isString()) {
                throw new InvalidException("type '" + type + "' needs a client-provided string id");
            }
            requestedId = requested.stringValue();
        }
        ResourceCodec.Input input = ResourceCodec.parseInput(node);
        if (TaskShow.COMMENT.equals(type)) {
            checkImpersonatedComment(plan, input.body());
        }
        // The body is validated before an id is drawn, so a rejected create does not consume a day counter.
        List<OwnerReference> owners = orEmpty(input.ownerReferences());
        if (owners.isEmpty()) {
            owners = ownership.builtinOwners(type, plan, requestedId, input.body());
        }
        ownership.checkOwners(plan, type, requestedId, owners);
        String id = requestedId != null ? requestedId : ids.nextId();
        ResourceKey key = new ResourceKey(type, plan, id);
        if (requestedId != null) {
            checkIdPattern(definition, requestedId);
            // Day ids are unique by construction; name ids must be unique across the plan tree.
            plans.requireUniqueInTree(type, plan, id);
        }
        // An api-key gets its secret here, before the body is admitted, so the stored hash is the one validated.
        String secret = ApiKeys.TYPE.equals(type) ? apiKeys.issue(input.body()) : null;
        Instant now = clock.instant();
        Resource candidate = new Resource(
                type,
                plan,
                key.id(),
                0,
                now,
                now,
                RequestActor.actor(),
                RequestActor.actor(),
                labelsOf(input),
                input.expireTime(),
                input.body(),
                owners,
                orEmpty(input.finalizers()),
                null);
        Admitted admitted =
                admission.admit(AdmissionRequest.Verb.CREATE, type, plan, id, null, candidate, dryRun, r -> {
                    types.validateBody(type, r.body());
                    TemporalFields.validate(type, null, r.body());
                    if (type.equals(TypeCatalog.DEFINITION_TYPE)) {
                        types.validateCreate(r, false);
                    }
                    if (ApiKeys.TYPE.equals(type)) {
                        apiKeys.validate(r);
                    }
                    if (WebhookSubscriptions.TYPE.equals(type)) {
                        checkSubscription(r);
                    }
                });
        if (dryRun) {
            return new Created(admitted.resource(), null);
        }
        boolean named = requestedId != null;
        List<Resource> stored = store.commit(List.of(new Mutation.Create(admitted.resource())), () -> {
            // checked again where no concurrent write can come between the check and the commit
            plans.requireExists(plan);
            plans.requireNotTerminating(plan);
            types.requireStored(type);
            if (named) {
                plans.requireUniqueInTree(type, plan, id);
            }
            admitted.recheck().run();
        });
        return new Created(stored.getFirst(), secret);
    }

    /** Like {@link #createResource}, for a plan; {@code node} is consumed. */
    private Created createPlanResource(String id, ObjectNode node, boolean dryRun) {
        node.remove("id");
        ResourceCodec.Input input = ResourceCodec.parseInput(node);
        Instant now = clock.instant();
        Resource candidate = new Resource(
                Plans.TYPE,
                id,
                id,
                0,
                now,
                now,
                RequestActor.actor(),
                RequestActor.actor(),
                labelsOf(input),
                input.expireTime(),
                input.body(),
                orEmpty(input.ownerReferences()),
                orEmpty(input.finalizers()),
                null);
        Admitted admitted = admission.admit(
                AdmissionRequest.Verb.CREATE,
                Plans.TYPE,
                id,
                id,
                null,
                candidate,
                dryRun,
                ResourceWriteService::checkPlanResource);
        if (dryRun) {
            return new Created(admitted.resource(), null);
        }
        List<Resource> stored = store.commit(List.of(new Mutation.Create(admitted.resource())), () -> {
            // the parent may have been deleted, or a cascade started, since the checks above
            PlanPath.parent(id).ifPresent(plans::requireExists);
            plans.requireNotTerminating(id);
            admitted.recheck().run();
        });
        return new Created(stored.getFirst(), null);
    }

    /** A plan cannot have owners: the garbage collector does not collect plans, so they would be without effect. */
    private static void checkPlanResource(Resource plan) {
        if (!plan.ownerReferences().isEmpty()) {
            throw new InvalidException("a plan cannot have ownerReferences");
        }
        TemporalFields.validate(Plans.TYPE, null, plan.body());
    }

    /**
     * A principal that may impersonate on comments only writes as the agent of one of its own taskruns on the task it
     * comments (PRD.md, Security, impersonation).
     */
    private void checkImpersonatedComment(String plan, ObjectNode body) {
        Principal principal = Principals.current().orElse(null);
        if (!RequestActor.impersonating()
                || principal == null
                || authorizer.allowsAllTypes(principal, Verb.IMPERSONATE)) {
            return;
        }
        String agent = RequestActor.actor().substring(WriteContextFilter.AGENT_PREFIX.length());
        String task = textOf(body, "task");
        ListQuery runs = new ListQuery(TASKRUN_TYPE, Set.of(plan), true, null, null, List.of(), 0, null);
        boolean own = store.list(runs).items().stream()
                .anyMatch(run -> principal.id().equals(run.createdBy())
                        && agent.equals(textOf(run.body(), "agent"))
                        && task != null
                        && task.equals(textOf(run.body(), "task")));
        if (!own) {
            throw new ForbiddenException(
                    "forbidden: " + principal.id() + " has no taskrun of this task with agent '" + agent + "'");
        }
    }

    /** {@code id} is the decoded path id of a validated route. */
    Resource replace(String plan, String type, String id, String ifMatch, boolean dryRun, byte[] body) {
        authorizer.checkWrite(type, Verb.UPDATE);
        ObjectNode node = RequestBodies.parseObject(body);
        Long expected = RequestBodies.expectedVersion(ifMatch, node.remove("version"));
        if (expected == null) {
            throw new InvalidException("replace needs the expected version: an If-Match header or a version member");
        }
        Resource current = plans.findWritable(type, plan, id);
        authorizer.checkResource(type, Verb.UPDATE, plan, id, current.body(), true);
        authorizer.checkResource(type, Verb.UPDATE, plan, id, node, true);
        if (ApiKeys.TYPE.equals(type)) {
            // The secret of a key cannot be changed by a replace: the stored hash and prefix are kept.
            ApiKeys.keepServerFields(current, node);
        }
        if (WebhookSubscriptions.TYPE.equals(type)) {
            // The secret is write-only: a replace without one keeps the stored secret.
            WebhookSubscriptions.keepSecret(current, node);
        }
        ResourceCodec.Input input = ResourceCodec.parseInput(node);
        Instant now = clock.instant();
        List<OwnerReference> owners = orEmpty(input.ownerReferences());
        if (owners.isEmpty()) {
            owners = ownership.builtinOwners(type, plan, id, input.body());
        }
        List<String> finalizers = orEmpty(input.finalizers());
        ownership.checkOwners(plan, type, id, owners);
        checkFinalizersAllowed(current, finalizers);
        ownership.checkFinalizerRemoval(type, current, finalizers);
        Resource candidate = new Resource(
                type,
                plan,
                id,
                current.version(),
                current.createdTime(),
                now,
                current.createdBy(),
                RequestActor.actor(),
                labelsOf(input),
                input.expireTime(),
                input.body(),
                owners,
                finalizers,
                current.deletionTime());
        Admitted admitted = admitUpdate(AdmissionRequest.Verb.REPLACE, type, plan, id, current, candidate, dryRun);
        if (dryRun) {
            checkExpectedVersion(current, expected);
            return admitted.resource();
        }
        return storeUpdate(admitted, expected);
    }

    /** {@code id} is the decoded path id of a validated route. */
    Resource patch(String plan, String type, String id, String ifMatch, boolean dryRun, byte[] body) {
        authorizer.checkWrite(type, Verb.PATCH);
        ObjectNode patch = RequestBodies.parseObject(body);
        for (String field : patch.propertyNames()) {
            if (Resource.SERVER_FIELDS.contains(field)) {
                throw new InvalidException("field '" + field + "' is set by the server and cannot be patched");
            }
        }
        if (ApiKeys.TYPE.equals(type)) {
            ApiKeys.checkPatch(patch);
        }
        Long expected = ifMatch == null ? null : RequestBodies.parseEtag(ifMatch);
        if (patch.has("finalizers") && expected == null) {
            // Two operators removing different finalizers must not overwrite each other (PRD.md, Garbage collection).
            throw new InvalidException("a change to finalizers needs an If-Match header (the expected version)");
        }
        for (int attempt = 1; ; attempt++) {
            Resource current = plans.findWritable(type, plan, id);
            authorizer.checkResource(type, Verb.PATCH, plan, id, current.body(), true);
            authorizer.checkResource(type, Verb.PATCH, plan, id, patch, false);
            Resource patched = applyPatch(current, patch, clock.instant());
            if (patch.has("ownerReferences")) {
                ownership.checkOwners(plan, type, id, patched.ownerReferences());
            }
            checkFinalizersAllowed(current, patched.finalizers());
            ownership.checkFinalizerRemoval(type, current, patched.finalizers());
            // Admission runs inside the loop, so a retry after a concurrent write is admitted against the latest
            // version.
            Admitted admitted = admitUpdate(AdmissionRequest.Verb.PATCH, type, plan, id, current, patched, dryRun);
            if (dryRun) {
                if (expected != null) {
                    checkExpectedVersion(current, expected);
                }
                return admitted.resource();
            }
            try {
                return storeUpdate(admitted, expected == null ? current.version() : expected);
            } catch (VersionConflictException conflict) {
                // With an If-Match the conflict is the answer; without one, re-read the latest version and merge again.
                if (expected != null || attempt >= MAX_WRITE_ATTEMPTS) {
                    throw conflict;
                }
            }
        }
    }

    /** {@code id} is the decoded path id of a validated route. */
    Deleted delete(
            String plan, String type, String id, String ifMatch, boolean dryRun, String propagation, boolean force) {
        authorizer.checkWrite(type, Verb.DELETE);
        boolean orphan = parseOrphan(propagation);
        Long expected = ifMatch == null ? null : RequestBodies.parseEtag(ifMatch);
        for (int attempt = 1; ; attempt++) {
            try {
                return deleteLatest(plan, type, id, expected, dryRun, orphan, force);
            } catch (VersionConflictException conflict) {
                // With an If-Match the conflict is the answer; without one, re-read the latest version and decide
                // again.
                if (expected != null || attempt >= MAX_WRITE_ATTEMPTS) {
                    throw conflict;
                }
            }
        }
    }

    /**
     * One attempt of a delete: reads the object, decides how to delete it and writes against the version read, so a write
     * in between (a new finalizer, another change) is a version conflict rather than lost.
     */
    private Deleted deleteLatest(
            String plan, String type, String id, Long expected, boolean dryRun, boolean orphan, boolean force) {
        Resource last = plans.findWritable(type, plan, id);
        authorizer.checkResource(type, Verb.DELETE, plan, id, last.body(), true);
        if (type.equals(TypeCatalog.DEFINITION_TYPE)) {
            types.validateDelete(last);
        }
        if (type.equals(WORKSPACE_TYPE)) {
            busyWorkspace.check(last, force);
        }
        Admitted admitted = admission.admit(AdmissionRequest.Verb.DELETE, type, plan, id, last, null, dryRun, r -> {});
        if (expected != null) {
            checkExpectedVersion(last, expected);
        }
        boolean addOrphan = orphan && !last.finalizers().contains(Resource.ORPHAN_FINALIZER);
        if (last.finalizers().isEmpty() && !orphan) {
            if (!dryRun) {
                store.commit(
                        List.of(new Mutation.Delete(ResourceKey.of(last), last.version())),
                        deleteGuard(last, admitted.recheck()));
            }
            return new Deleted(last, false);
        }
        // Finalizers present (or orphan): the object stays until its finalizers are gone.
        if (last.isDeleting() && !addOrphan) {
            // Already being deleted: nothing to change, so a repeated delete writes nothing.
            return new Deleted(last, true);
        }
        List<String> finalizers = new ArrayList<>(last.finalizers());
        if (addOrphan) {
            finalizers.add(Resource.ORPHAN_FINALIZER);
        }
        Instant now = clock.instant();
        Resource marked = new Resource(
                last.type(),
                last.plan(),
                last.id(),
                last.version(),
                last.createdTime(),
                now,
                last.createdBy(),
                RequestActor.actor(),
                last.labels(),
                last.expireTime(),
                last.body(),
                last.ownerReferences(),
                finalizers,
                last.deletionTime() != null ? last.deletionTime() : now);
        if (dryRun) {
            return new Deleted(marked, true);
        }
        Resource stored = store.commit(
                        List.of(new Mutation.Update(marked, last.version())), deleteGuard(last, admitted.recheck()))
                .getFirst();
        return new Deleted(stored, true);
    }

    /**
     * Deletes a plan. An empty plan without finalizers is removed at once. With finalizers it gets its
     * {@code deletionTime} and goes once they are removed. A plan that is not empty needs {@code cascade}: it is marked
     * the same way, and the garbage collector empties and removes it.
     */
    Deleted deletePlan(String id, boolean cascade, String ifMatch, boolean dryRun) {
        authorizer.checkWrite(Plans.TYPE, Verb.DELETE);
        Long expected = ifMatch == null ? null : RequestBodies.parseEtag(ifMatch);
        for (int attempt = 1; ; attempt++) {
            try {
                return deleteLatestPlan(id, cascade, expected, dryRun);
            } catch (VersionConflictException conflict) {
                // the plan changed since it was read: read it again and decide again
                if (expected != null || attempt >= MAX_WRITE_ATTEMPTS) {
                    throw conflict;
                }
            } catch (PlanNotEmptyException notEmpty) {
                // something was created in the plan before the commit: a cascade goes on with a non-empty plan
                if (!cascade || attempt >= MAX_WRITE_ATTEMPTS) {
                    throw notEmpty;
                }
            }
        }
    }

    /** One attempt of a plan delete, written against the version read. */
    private Deleted deleteLatestPlan(String id, boolean cascade, Long expected, boolean dryRun) {
        ResourceNames.checkPlan(id);
        Resource last =
                plans.find(id).orElseThrow(() -> new NotFoundException("plan '" + id + "' does not exist", null));
        if (PlanPath.ROOT.equals(id)) {
            throw new InvalidException("the server root plan cannot be deleted");
        }
        boolean empty = !plans.hasContents(id);
        if (!empty) {
            if (!cascade) {
                throw new PlanNotEmptyException(id);
            }
            authorizer.checkAllTypes(Verb.DELETE);
        }
        Admitted admitted =
                admission.admit(AdmissionRequest.Verb.DELETE, Plans.TYPE, id, id, last, null, dryRun, r -> {});
        if (expected != null) {
            checkExpectedVersion(last, expected);
        }
        if (empty && last.finalizers().isEmpty()) {
            if (!dryRun) {
                store.commit(List.of(new Mutation.Delete(ResourceKey.of(last), last.version())), () -> {
                    requireEmpty(id);
                    admitted.recheck().run();
                });
            }
            return new Deleted(last, false);
        }
        if (last.isDeleting()) {
            return new Deleted(last, true);
        }
        Instant now = clock.instant();
        Resource terminating = new Resource(
                last.type(),
                last.plan(),
                last.id(),
                last.version(),
                last.createdTime(),
                now,
                last.createdBy(),
                RequestActor.actor(),
                last.labels(),
                last.expireTime(),
                last.body(),
                last.ownerReferences(),
                last.finalizers(),
                now);
        if (dryRun) {
            return new Deleted(terminating, true);
        }
        Resource stored = store.commit(List.of(new Mutation.Update(terminating, last.version())), () -> {
                    if (!cascade) {
                        requireEmpty(id);
                    }
                    admitted.recheck().run();
                })
                .getFirst();
        return new Deleted(stored, true);
    }

    private void requireEmpty(String plan) {
        if (plans.hasContents(plan)) {
            throw new PlanNotEmptyException(plan);
        }
    }

    /**
     * The commit guard of a delete: a type is checked again for resources, which a concurrent create may have added since
     * the first check.
     */
    private Runnable deleteGuard(Resource target, Runnable recheck) {
        if (!TypeCatalog.DEFINITION_TYPE.equals(target.type())) {
            return recheck;
        }
        return () -> {
            types.validateDelete(target);
            recheck.run();
        };
    }

    /** {@code background} (the default) or {@code orphan}: true for orphan; other values are rejected. */
    private static boolean parseOrphan(String propagation) {
        if (propagation == null || propagation.equals("background")) {
            return false;
        }
        if (propagation.equals("orphan")) {
            return true;
        }
        throw new InvalidException("propagation must be background or orphan, not '" + propagation + "'");
    }

    private Admitted admitUpdate(
            AdmissionRequest.Verb verb,
            String type,
            String plan,
            String id,
            Resource current,
            Resource candidate,
            boolean dryRun) {
        return admission.admit(verb, type, plan, id, current, candidate, dryRun, r -> {
            if (Plans.TYPE.equals(type)) {
                checkPlanResource(r);
                return;
            }
            types.validateBody(type, r.body());
            TemporalFields.validate(type, current.body(), r.body());
            if (type.equals(TypeCatalog.DEFINITION_TYPE)) {
                types.validateUpdate(current, r);
            }
            if (ApiKeys.TYPE.equals(type)) {
                apiKeys.validate(r);
            }
            if (WebhookSubscriptions.TYPE.equals(type)) {
                checkSubscription(r);
            }
        });
    }

    /**
     * A webhook subscription delivers the changes of its types in its own plan and the sub-plans, so writing one needs the
     * permission to watch each type (PRD.md, D13). A pinned token is refused: its constraints are not applied to deliveries.
     * A root-scoped type has no changes outside the root plan, and its watch would fail.
     */
    private void checkSubscription(Resource subscription) {
        authorizer.checkUnconstrained();
        for (JsonNode name : subscription.body().path("types")) {
            String watched = name.stringValue();
            authorizer.check(watched, Verb.WATCH);
            if (types.contains(watched)) {
                QueryRules.definitionFor(types, subscription.plan(), watched);
            }
        }
    }

    /**
     * Stores an update. An update that leaves a deleting object without finalizers removes it instead: the last finalizer
     * going is what ends a delete (PRD.md, Garbage collection, step 2). Returns the last state for a removal.
     */
    private Resource storeUpdate(Admitted admitted, Long expected) {
        Resource resource = admitted.resource();
        boolean isPlan = Plans.TYPE.equals(resource.type());
        // A terminating plan that still has contents stays: the garbage collector removes it once it is empty.
        if (resource.isDeleting() && resource.finalizers().isEmpty() && !(isPlan && plans.hasContents(resource.id()))) {
            Runnable guard = deleteGuard(resource, admitted.recheck());
            store.commit(List.of(new Mutation.Delete(ResourceKey.of(resource), expected)), () -> {
                if (isPlan) {
                    requireEmpty(resource.id());
                }
                guard.run();
            });
            return resource;
        }
        return store.commit(List.of(new Mutation.Update(resource, expected)), admitted.recheck())
                .getFirst();
    }

    /** The precondition check a dry run makes in place of the store's own. */
    private static void checkExpectedVersion(Resource current, long expected) {
        if (current.version() != expected) {
            throw new VersionConflictException(
                    "expected version " + expected + " but the stored version is " + current.version(),
                    current.type() + "/" + current.plan() + "/" + current.id());
        }
    }

    /** Merge-patches the body, labels and expireTime of {@code current}; the result keeps the stored identity. */
    private static Resource applyPatch(Resource current, ObjectNode patch, Instant now) {
        ObjectNode bodyPatch = MAPPER.createObjectNode();
        Map<String, String> labels = current.labels();
        Instant expireTime = current.expireTime();
        List<OwnerReference> owners = current.ownerReferences();
        List<String> finalizers = current.finalizers();
        for (Map.Entry<String, JsonNode> field : patch.properties()) {
            switch (field.getKey()) {
                case "labels" -> labels = patchLabels(current.labels(), field.getValue());
                case "expireTime" ->
                    expireTime =
                            field.getValue().isNull() ? null : ResourceCodec.parseTime(field.getValue(), "expireTime");
                case "ownerReferences" -> owners = ResourceCodec.parseOwnerReferences(field.getValue());
                case "finalizers" -> finalizers = ResourceCodec.parseFinalizers(field.getValue());
                default -> bodyPatch.set(field.getKey(), field.getValue());
            }
        }
        ObjectNode merged = MergePatch.apply(current.body(), bodyPatch);
        return new Resource(
                current.type(),
                current.plan(),
                current.id(),
                current.version(),
                current.createdTime(),
                now,
                current.createdBy(),
                RequestActor.actor(),
                labels,
                expireTime,
                merged,
                owners,
                finalizers,
                current.deletionTime());
    }

    private static Map<String, String> patchLabels(Map<String, String> current, JsonNode patch) {
        if (patch.isNull()) {
            return Map.of();
        }
        if (!patch.isObject()) {
            throw new InvalidException("labels patch must be a JSON object or null");
        }
        ObjectNode labels = MAPPER.createObjectNode();
        current.forEach(labels::put);
        return ResourceCodec.parseLabels(MergePatch.apply(labels, (ObjectNode) patch));
    }

    private static void checkIdPattern(TypeDefinition definition, String id) {
        if (definition.idPattern() != null && !Pattern.matches(definition.idPattern(), id)) {
            throw new InvalidException(
                    "id '" + id + "' does not match the id pattern of type '" + definition.name() + "'");
        }
    }
}
