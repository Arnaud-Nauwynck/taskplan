package org.taskplan.server.api;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.util.UriUtils;
import org.taskplan.server.admission.AdmissionChain;
import org.taskplan.server.admission.AdmissionHookDefinition;
import org.taskplan.server.admission.AdmissionHookRegistry;
import org.taskplan.server.admission.AdmissionRequest;
import org.taskplan.server.core.Aggregation;
import org.taskplan.server.core.ApiExceptions.BusyException;
import org.taskplan.server.core.ApiExceptions.IdempotencyMismatchException;
import org.taskplan.server.core.ApiExceptions.InvalidException;
import org.taskplan.server.core.ApiExceptions.NotFoundException;
import org.taskplan.server.core.ApiExceptions.VersionConflictException;
import org.taskplan.server.core.ErrorCode;
import org.taskplan.server.core.ExpiryReaper;
import org.taskplan.server.core.IdGenerator;
import org.taskplan.server.core.IdempotencyCache;
import org.taskplan.server.core.IdempotencyRecords;
import org.taskplan.server.core.ListQuery;
import org.taskplan.server.core.ListResult;
import org.taskplan.server.core.MergePatch;
import org.taskplan.server.core.OwnerReference;
import org.taskplan.server.core.PlanPath;
import org.taskplan.server.core.Plans;
import org.taskplan.server.core.Resource;
import org.taskplan.server.core.ResourceCodec;
import org.taskplan.server.core.ResourceKey;
import org.taskplan.server.core.ResourceNames;
import org.taskplan.server.core.ResourceStore;
import org.taskplan.server.core.Selectors;
import org.taskplan.server.core.TextSearch;
import org.taskplan.server.core.TypeCatalog;
import org.taskplan.server.core.TypeDefinition;
import org.taskplan.server.core.TypeDefinition.IdStrategy;
import org.taskplan.server.core.WriteContext;
import org.taskplan.server.operators.webhook.WebhookSubscriptions;
import org.taskplan.server.security.ApiKeys;
import org.taskplan.server.security.Authorizer;
import org.taskplan.server.security.Principal;
import org.taskplan.server.security.Principals;
import org.taskplan.server.security.Verb;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * The one generic controller for every resource type (PRD.md, Resource model; PRD-technical.md, HTTP conventions). Paths:
 * {@code /api/v1/plans/{plan}/{type}} for create and {@code .../{id}} for get, replace, merge-patch and delete.
 *
 * <ul>
 *   <li>Concurrency (PRD.md, C10): replace requires the expected version (an {@code If-Match} header or a {@code version}
 *       body member). Merge-patch takes an optional {@code If-Match}; without it the patch is applied atomically to the
 *       latest version, retrying internally on a concurrent write.
 *   <li>{@code ETag} is the quoted resource version.
 *   <li>Create takes an optional {@code Idempotency-Key}: a retry with the same key, plan, type and body returns the first
 *       result; the same key with a different request is {@code idempotency_mismatch} (422). See {@link IdempotencyCache}.
 *   <li>Authorship is the principal the request authenticated as ({@link #actor()}); writes outside a request use the
 *       placeholder {@value #ANONYMOUS}.
 * </ul>
 */
@RestController
@RequestMapping("/api/v1/plans/{plan}/{type}")
public class ResourceController {

    /** Principal recorded on writes made outside an authenticated request. */
    static final String ANONYMOUS = "anonymous";

    /** The principal of the request in progress (its {@code kind:name} id), or {@link #ANONYMOUS} outside a request. */
    static String actor() {
        return Principals.current().map(Principal::id).orElse(ANONYMOUS);
    }

    private static final String WORKSPACE_TYPE = "workspace";
    private static final String TASKRUN_TYPE = "taskrun";
    private static final String ARTIFACT_TYPE = "artifact";
    private static final Set<String> UNFINISHED_PHASES = Set.of("pending", "running");

    /** Request header that makes a create retry-safe. */
    static final String IDEMPOTENCY_KEY = "Idempotency-Key";

    /** Largest page a list request may ask for. */
    public static final int MAX_PAGE_SIZE = 500;

    /** Attempts of an unconditional merge-patch before it reports a conflict. */
    static final int MAX_PATCH_ATTEMPTS = 10;

    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    private final ResourceStore store;
    private final IdGenerator ids;
    private final TypeCatalog types;
    private final Plans plans;
    private final Clock clock;
    private final IdempotencyRecords idempotency;
    private final AdmissionHookRegistry hooks;
    private final ApiKeys apiKeys;
    private final Authorizer authorizer;
    private final ExpiryReaper expiryReaper;

    public ResourceController(
            ResourceStore store,
            IdGenerator ids,
            TypeCatalog types,
            Plans plans,
            Clock clock,
            IdempotencyRecords idempotency,
            AdmissionHookRegistry hooks,
            ApiKeys apiKeys,
            Authorizer authorizer,
            ExpiryReaper expiryReaper) {
        this.store = store;
        this.ids = ids;
        this.types = types;
        this.plans = plans;
        this.clock = clock;
        this.idempotency = idempotency;
        this.hooks = hooks;
        this.apiKeys = apiKeys;
        this.authorizer = authorizer;
        this.expiryReaper = expiryReaper;
    }

    /** A created resource, with the secret of a new api-key (null for other types and for dry runs). */
    private record Created(Resource resource, String secret) {}

    @PostMapping
    public ResponseEntity<String> create(
            @PathVariable String plan,
            @PathVariable String type,
            @RequestHeader(name = IDEMPOTENCY_KEY, required = false) String idempotencyKey,
            @RequestParam(name = "dryRun", defaultValue = "false") boolean dryRun,
            @RequestBody byte[] body) {
        ResourceNames.checkPlan(plan);
        TypeDefinition definition = definitionFor(types, plan, type);
        authorizer.checkWrite(type, Verb.CREATE);
        plans.requireExists(plan);
        plans.requireNotTerminating(plan);
        ObjectNode node = parseObject(body);
        authorizer.checkResource(type, Verb.CREATE, plan, null, node, true);
        // A dry run persists nothing, so it is not recorded under the idempotency key either.
        if (idempotencyKey == null || dryRun) {
            return createdResponse(createResource(plan, type, definition, node, dryRun));
        }
        String key = checkIdempotencyKey(idempotencyKey);
        String fingerprint = IdempotencyCache.fingerprint(plan, type, node.toString());
        // Held across check and create, so two concurrent requests with one key cannot both create.
        try (IdempotencyRecords.Reservation reservation = idempotency.reserve(actor(), key)) {
            Optional<IdempotencyCache.Entry> first = reservation.first();
            if (first.isPresent()) {
                if (!first.get().fingerprint().equals(fingerprint)) {
                    throw new IdempotencyMismatchException(key);
                }
                // The secret of an api-key is not kept, so a replay returns the key without it.
                return createdResponse(new Created(first.get().resource(), null));
            }
            Created created = createResource(plan, type, definition, node, false);
            reservation.record(fingerprint, created.resource());
            return createdResponse(created);
        }
    }

    private static String checkIdempotencyKey(String key) {
        if (key.isBlank() || key.length() > IdempotencyCache.MAX_KEY_LENGTH) {
            throw new InvalidException(
                    "Idempotency-Key must be 1 to " + IdempotencyCache.MAX_KEY_LENGTH + " characters");
        }
        return key;
    }

    private static ResponseEntity<String> createdResponse(Created created) {
        return written(
                HttpStatus.CREATED, created.resource(), location(ResourceKey.of(created.resource())), created.secret());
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
        // The body is validated before an id is drawn, so a rejected create does not consume a day counter.
        List<OwnerReference> owners = orEmpty(input.ownerReferences());
        if (owners.isEmpty()) {
            owners = builtinOwners(type, plan, requestedId, input.body());
        }
        checkOwners(plan, type, requestedId, owners);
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
                actor(),
                actor(),
                labelsOf(input),
                input.expireTime(),
                input.body(),
                owners,
                orEmpty(input.finalizers()),
                null);
        Resource admitted = admit(AdmissionRequest.Verb.CREATE, type, plan, id, null, candidate, dryRun, r -> {
            types.validateBody(type, r.body());
            if (type.equals(TypeCatalog.DEFINITION_TYPE)) {
                types.validateCreate(r, false);
            }
            if (ApiKeys.TYPE.equals(type)) {
                apiKeys.validate(r);
            }
        });
        return dryRun ? new Created(admitted, null) : new Created(store.create(admitted), secret);
    }

    /** One object, without includes (the in-process client's form). */
    public ResponseEntity<String> get(String plan, String type, String id) {
        return get(plan, type, id, null);
    }

    /**
     * One object. With {@code include} (task only, see {@link TaskShow}) the response is the aggregated task document:
     * the task plus the requested comments, context, lease and dependencies, read in this one request.
     */
    @GetMapping("/{id}")
    public ResponseEntity<String> get(
            @PathVariable String plan,
            @PathVariable String type,
            @PathVariable("id") String rawId,
            @RequestParam(name = "include", required = false) String include) {
        String id = pathId(rawId);
        validateRoute(plan, type, id);
        authorizer.check(type, Verb.GET);
        plans.requireExists(plan);
        // An expired resource is absent here; reap it now rather than at the next sweep, so watchers see DELETED
        // promptly.
        for (String candidate : PlanPath.ancestorsOrSelf(plan)) {
            expiryReaper.reap(new ResourceKey(type, candidate, id));
        }
        Resource found = plans.findVisible(type, plan, id).orElseThrow(() -> notFound(type, plan, id));
        authorizer.checkResource(type, Verb.GET, plan, id, found.body(), true);
        if (include == null) {
            return written(HttpStatus.OK, found, null);
        }
        if (!TaskShow.TASK.equals(type)) {
            throw new InvalidException("include is only supported for the task type, not '" + type + "'");
        }
        Set<String> includes = TaskShow.parseIncludes(include);
        if (includes.contains("comments") || includes.contains("context")) {
            authorizer.check(TaskShow.COMMENT, Verb.LIST);
        }
        if (includes.contains("lease")) {
            authorizer.check(TaskShow.LEASE, Verb.GET);
        }
        if (includes.contains("dependants")) {
            authorizer.checkList(TaskShow.TASK, plan);
        }
        String json = MAPPER.writeValueAsString(new TaskShow(plans).document(found, plan, includes));
        return ResponseEntity.ok()
                .contentType(MediaType.APPLICATION_JSON)
                .header(HttpHeaders.ETAG, "\"" + found.version() + "\"")
                .body(json);
    }

    @PutMapping("/{id}")
    public ResponseEntity<String> replace(
            @PathVariable String plan,
            @PathVariable String type,
            @PathVariable("id") String rawId,
            @RequestHeader(name = HttpHeaders.IF_MATCH, required = false) String ifMatch,
            @RequestParam(name = "dryRun", defaultValue = "false") boolean dryRun,
            @RequestBody byte[] body) {
        String id = pathId(rawId);
        validateRoute(plan, type, id);
        authorizer.checkWrite(type, Verb.UPDATE);
        ObjectNode node = parseObject(body);
        Long expected = expectedVersion(ifMatch, node.remove("version"));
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
            owners = builtinOwners(type, plan, id, input.body());
        }
        List<String> finalizers = orEmpty(input.finalizers());
        checkOwners(plan, type, id, owners);
        checkFinalizersAllowed(current, finalizers);
        checkFinalizerRemoval(type, current, finalizers);
        Resource candidate = new Resource(
                type,
                plan,
                id,
                current.version(),
                current.createdTime(),
                now,
                current.createdBy(),
                actor(),
                labelsOf(input),
                input.expireTime(),
                input.body(),
                owners,
                finalizers,
                current.deletionTime());
        Resource admitted = admit(AdmissionRequest.Verb.REPLACE, type, plan, id, current, candidate, dryRun, r -> {
            types.validateBody(type, r.body());
            if (type.equals(TypeCatalog.DEFINITION_TYPE)) {
                types.validateUpdate(current, r);
            }
            if (ApiKeys.TYPE.equals(type)) {
                apiKeys.validate(r);
            }
        });
        if (dryRun) {
            checkExpectedVersion(current, expected);
            return written(HttpStatus.OK, admitted, null);
        }
        return written(HttpStatus.OK, storeUpdate(admitted, expected), null);
    }

    @PatchMapping(value = "/{id}", consumes = "application/merge-patch+json")
    public ResponseEntity<String> patch(
            @PathVariable String plan,
            @PathVariable String type,
            @PathVariable("id") String rawId,
            @RequestHeader(name = HttpHeaders.IF_MATCH, required = false) String ifMatch,
            @RequestParam(name = "dryRun", defaultValue = "false") boolean dryRun,
            @RequestBody byte[] body) {
        String id = pathId(rawId);
        validateRoute(plan, type, id);
        authorizer.checkWrite(type, Verb.PATCH);
        ObjectNode patch = parseObject(body);
        for (String field : patch.propertyNames()) {
            if (Resource.SERVER_FIELDS.contains(field)) {
                throw new InvalidException("field '" + field + "' is set by the server and cannot be patched");
            }
        }
        if (ApiKeys.TYPE.equals(type)) {
            ApiKeys.checkPatch(patch);
        }
        Long expected = ifMatch == null ? null : parseEtag(ifMatch);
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
                checkOwners(plan, type, id, patched.ownerReferences());
            }
            checkFinalizersAllowed(current, patched.finalizers());
            checkFinalizerRemoval(type, current, patched.finalizers());
            // Admission runs inside the loop, so a retry after a concurrent write is admitted against the latest
            // version.
            Resource admitted = admit(AdmissionRequest.Verb.PATCH, type, plan, id, current, patched, dryRun, r -> {
                types.validateBody(type, r.body());
                if (type.equals(TypeCatalog.DEFINITION_TYPE)) {
                    types.validateUpdate(current, r);
                }
                if (ApiKeys.TYPE.equals(type)) {
                    apiKeys.validate(r);
                }
            });
            if (dryRun) {
                if (expected != null) {
                    checkExpectedVersion(current, expected);
                }
                return written(HttpStatus.OK, admitted, null);
            }
            try {
                return written(
                        HttpStatus.OK, storeUpdate(admitted, expected == null ? current.version() : expected), null);
            } catch (VersionConflictException conflict) {
                // With an If-Match the conflict is the answer; without one, re-read the latest version and merge again.
                if (expected != null || attempt >= MAX_PATCH_ATTEMPTS) {
                    throw conflict;
                }
            }
        }
    }

    /** A delete without the {@code propagation} parameter (the in-process client's form): background. */
    public ResponseEntity<String> delete(String plan, String type, String id, String ifMatch, boolean dryRun) {
        return delete(plan, type, id, ifMatch, dryRun, null, false);
    }

    /**
     * Deletes one object (PRD.md, Garbage collection). An object with finalizers is not removed: the delete sets its
     * {@code deletionTime} and answers 202 with it, and the object goes once its last finalizer is removed. With
     * {@code propagation=orphan} the object gets the orphan finalizer, so the garbage collector detaches it from its
     * dependents before it goes. Dependents of a removed object are collected by the garbage collector ({@code background},
     * the default).
     *
     * <p>A busy workspace (an unexpired workspace lease, or an unfinished taskrun) is refused with 409 {@code busy} unless
     * {@code force=true}, which needs the admin role. The server's own principals (garbage collector, operators) are not
     * refused.
     */
    @DeleteMapping("/{id}")
    public ResponseEntity<String> delete(
            @PathVariable String plan,
            @PathVariable String type,
            @PathVariable("id") String rawId,
            @RequestHeader(name = HttpHeaders.IF_MATCH, required = false) String ifMatch,
            @RequestParam(name = "dryRun", defaultValue = "false") boolean dryRun,
            @RequestParam(name = "propagation", required = false) String propagation,
            @RequestParam(name = "force", defaultValue = "false") boolean force) {
        String id = pathId(rawId);
        validateRoute(plan, type, id);
        authorizer.checkWrite(type, Verb.DELETE);
        boolean orphan = parseOrphan(propagation);
        Long expected = ifMatch == null ? null : parseEtag(ifMatch);
        Resource last = plans.findWritable(type, plan, id);
        authorizer.checkResource(type, Verb.DELETE, plan, id, last.body(), true);
        if (type.equals(TypeCatalog.DEFINITION_TYPE)) {
            types.validateDelete(last);
        }
        if (type.equals(WORKSPACE_TYPE)) {
            checkNotBusy(last, force);
        }
        admit(AdmissionRequest.Verb.DELETE, type, plan, id, last, null, dryRun, r -> {});
        boolean addOrphan = orphan && !last.finalizers().contains(Resource.ORPHAN_FINALIZER);
        if (last.finalizers().isEmpty() && !orphan) {
            if (dryRun) {
                if (expected != null) {
                    checkExpectedVersion(last, expected);
                }
                return written(HttpStatus.OK, last, null);
            }
            store.delete(ResourceKey.of(last), expected);
            return written(HttpStatus.OK, last, null);
        }
        // Finalizers present (or orphan): the object stays until its finalizers are gone.
        if (last.isDeleting() && !addOrphan) {
            // Already being deleted: nothing to change, so a repeated delete writes nothing.
            if (expected != null) {
                checkExpectedVersion(last, expected);
            }
            return written(HttpStatus.ACCEPTED, last, null);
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
                actor(),
                last.labels(),
                last.expireTime(),
                last.body(),
                last.ownerReferences(),
                finalizers,
                last.deletionTime() != null ? last.deletionTime() : now);
        if (dryRun) {
            if (expected != null) {
                checkExpectedVersion(last, expected);
            }
            return written(HttpStatus.ACCEPTED, marked, null);
        }
        return written(HttpStatus.ACCEPTED, store.update(marked, expected), null);
    }

    /**
     * Refuses to delete a busy workspace (PRD.md, Garbage collection, Busy workspace). {@code force} skips the check and
     * needs the admin role, as a plan cascade does. A workspace already being deleted was accepted before, so a repeated
     * delete is not checked again. The system principals act for the server (cascade and owner collection, pool scale
     * down of a workspace whose runner still heartbeats) and are not refused.
     */
    private void checkNotBusy(Resource workspace, boolean force) {
        if (force) {
            authorizer.checkAllTypes(Verb.DELETE);
            return;
        }
        boolean system = Principals.current()
                .map(principal -> principal.kind() == Principal.PrincipalKind.SYSTEM)
                .orElse(false);
        if (system || workspace.isDeleting()) {
            return;
        }
        String key = WORKSPACE_TYPE + "/" + workspace.plan() + "/" + workspace.id();
        Instant now = clock.instant();
        boolean leased = store.get(new ResourceKey(TaskShow.LEASE, workspace.plan(), workspace.id()))
                .filter(lease -> WORKSPACE_TYPE.equals(textOf(lease.body(), "resourceType")))
                .filter(lease ->
                        lease.expireTime() == null || lease.expireTime().isAfter(now))
                .isPresent();
        if (leased) {
            throw new BusyException(
                    "workspace '" + workspace.id() + "' holds an unexpired lease; delete with force=true to override",
                    key);
        }
        // runs of the workspace's plan and of its sub-plans, which see the workspace
        ListQuery runs = new ListQuery(TASKRUN_TYPE, Set.of(workspace.plan()), true, null, null, List.of(), 0, null);
        for (Resource run : store.list(runs).items()) {
            if (workspace.id().equals(textOf(run.body(), "workspace"))
                    && UNFINISHED_PHASES.contains(textOf(run.body(), "phase"))) {
                throw new BusyException(
                        "workspace '" + workspace.id() + "' has the unfinished taskrun '" + run.id()
                                + "'; delete with force=true to override",
                        key);
            }
        }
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

    /**
     * Stores an update. An update that leaves a deleting object without finalizers removes it instead: the last finalizer
     * going is what ends a delete (PRD.md, Garbage collection, step 2). Returns the last state for a removal.
     */
    private Resource storeUpdate(Resource admitted, Long expected) {
        if (admitted.isDeleting() && admitted.finalizers().isEmpty()) {
            store.delete(ResourceKey.of(admitted), expected);
            return admitted;
        }
        return store.update(admitted, expected);
    }

    /**
     * Removing a finalizer needs the right to delete the object (PRD.md, Garbage collection): an operator removes its own
     * finalizer as the cleanup of a delete it was asked to finish.
     */
    private void checkFinalizerRemoval(String type, Resource current, List<String> next) {
        if (current != null && !next.containsAll(current.finalizers())) {
            authorizer.check(type, Verb.DELETE);
        }
    }

    /** A deleting object may only lose finalizers (PRD.md, Garbage collection). */
    private static void checkFinalizersAllowed(Resource current, List<String> finalizers) {
        if (current == null || !current.isDeleting()) {
            return;
        }
        for (String name : finalizers) {
            if (!current.finalizers().contains(name)) {
                throw new InvalidException(
                        ErrorCode.DELETION_IN_PROGRESS,
                        "finalizer '" + name + "' cannot be added to an object that is being deleted",
                        List.of());
            }
        }
    }

    /**
     * Owners must exist and be visible from {@code plan} (the same plan or an ancestor), and the ownership graph must stay
     * acyclic: no owner may reach the dependent {@code type}/{@code id} through its own owners. Dependent id is null on
     * create, when it cannot close a cycle.
     */
    private void checkOwners(String plan, String type, String id, List<OwnerReference> owners) {
        Deque<Resource> pending = new ArrayDeque<>();
        for (OwnerReference owner : owners) {
            Resource found = plans.findVisible(owner.type(), plan, owner.id())
                    .orElseThrow(() -> new InvalidException(
                            ErrorCode.DANGLING_OWNER,
                            "owner " + owner.type() + " '" + owner.id() + "' does not exist in plan " + plan
                                    + " or its ancestors",
                            List.of()));
            pending.add(found);
        }
        Set<String> seen = new HashSet<>();
        while (!pending.isEmpty()) {
            Resource owner = pending.poll();
            if (id != null && owner.type().equals(type) && owner.id().equals(id)) {
                throw new InvalidException(
                        ErrorCode.OWNER_CYCLE,
                        "ownerReferences would make " + type + " '" + id + "' its own owner",
                        List.of());
            }
            if (!seen.add(owner.type() + "/" + owner.plan() + "/" + owner.id())) {
                continue;
            }
            for (OwnerReference up : owner.ownerReferences()) {
                plans.findVisible(up.type(), owner.plan(), up.id()).ifPresent(pending::add);
            }
        }
    }

    /**
     * The owner a built-in type gets on create and replace when the writer names none (PRD.md, Garbage collection,
     * built-in usage): a comment and a taskrun are owned by their task, an artifact by its taskrun or else by its task, a
     * lease by the task or workspace it holds (the lease id is the id of that resource). Only an owner that exists is set,
     * so a write that names none keeps working as before.
     */
    private List<OwnerReference> builtinOwners(String type, String plan, String id, ObjectNode body) {
        Optional<OwnerReference> owner = switch (type) {
            case TaskShow.COMMENT, TASKRUN_TYPE -> existingOwner(plan, TaskShow.TASK, textOf(body, "task"));
            case ARTIFACT_TYPE ->
                existingOwner(plan, TASKRUN_TYPE, textOf(body, "taskrun"))
                        .or(() -> existingOwner(plan, TaskShow.TASK, textOf(body, "task")));
            case TaskShow.LEASE -> {
                String held = textOf(body, "resourceType");
                yield TaskShow.TASK.equals(held) || WORKSPACE_TYPE.equals(held)
                        ? existingOwner(plan, held, id)
                        : Optional.empty();
            }
            default -> Optional.empty();
        };
        return owner.stream().toList();
    }

    private Optional<OwnerReference> existingOwner(String plan, String type, String id) {
        if (id == null || id.isBlank() || plans.findVisible(type, plan, id).isEmpty()) {
            return Optional.empty();
        }
        return Optional.of(new OwnerReference(type, id));
    }

    private static String textOf(ObjectNode body, String field) {
        JsonNode value = body.get(field);
        return value != null && value.isString() ? value.stringValue() : null;
    }

    private static <T> List<T> orEmpty(List<T> values) {
        return values == null ? List.of() : values;
    }

    /**
     * Runs the admission chain for one write (PRD.md, Admission hooks). {@code current} is the stored resource (null on
     * create), {@code candidate} the resource as the write would store it (null on delete), and {@code schema} checks the
     * object after mutation. Returns the admitted candidate, or null on delete. Nothing is stored here.
     */
    private Resource admit(
            AdmissionRequest.Verb verb,
            String type,
            String plan,
            String id,
            Resource current,
            Resource candidate,
            boolean dryRun,
            Consumer<Resource> schema) {
        ObjectNode object = candidate == null ? null : ResourceCodec.toNode(candidate);
        ObjectNode old = current == null ? null : ResourceCodec.toNode(current);
        AdmissionRequest request =
                new AdmissionRequest(requestUid(), verb, type, plan, id, actor(), object, old, dryRun);
        // Hooks are never run for writes to admission-hook resources, so a broken hook can always be fixed or removed.
        boolean hookResource = AdmissionHookDefinition.TYPE.equals(type);
        AdmissionChain chain = hookResource ? AdmissionChain.none() : hooks.chainFor(plan);
        Consumer<Resource> checked = hookResource
                ? r -> {
                    schema.accept(r);
                    hooks.validate(r);
                }
                : schema;
        ObjectNode admitted = chain.admit(request, node -> checked.accept(fromNode(node, candidate)));
        return admitted == null ? null : fromNode(admitted, candidate);
    }

    /**
     * Turns an admitted wire object back into a resource. Server-owned fields must be as the candidate had them: a hook
     * may change the body, labels and expireTime, never the identity or the system fields.
     */
    private static Resource fromNode(ObjectNode node, Resource candidate) {
        ObjectNode original = ResourceCodec.toNode(candidate);
        for (String field : Resource.SERVER_FIELDS) {
            if (!Objects.equals(node.get(field), original.get(field))) {
                throw new InvalidException("admission cannot change the server-set field '" + field + "'");
            }
        }
        ObjectNode input = node.deepCopy();
        for (String field : Resource.SERVER_FIELDS) {
            input.remove(field);
        }
        ResourceCodec.Input parsed = ResourceCodec.parseInput(input);
        return new Resource(
                candidate.type(),
                candidate.plan(),
                candidate.id(),
                candidate.version(),
                candidate.createdTime(),
                candidate.updatedTime(),
                candidate.createdBy(),
                candidate.updatedBy(),
                labelsOf(parsed),
                parsed.expireTime(),
                parsed.body(),
                orEmpty(parsed.ownerReferences()),
                orEmpty(parsed.finalizers()),
                candidate.deletionTime());
    }

    /** Correlation id of the request in progress, or a fresh one outside a request. */
    private static String requestUid() {
        return WriteContext.CURRENT.isBound()
                ? WriteContext.CURRENT.get().requestId()
                : UUID.randomUUID().toString();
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
    private Resource applyPatch(Resource current, ObjectNode patch, Instant now) {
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
                actor(),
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

    /** A list without {@code q} or {@code include} (the in-process client's form). */
    public ResponseEntity<String> list(
            String plan,
            String type,
            boolean inherit,
            String labelSelector,
            String fieldSelector,
            String sort,
            int limit,
            String continueToken) {
        return list(
                plan,
                type,
                inherit,
                false,
                labelSelector,
                fieldSelector,
                sort,
                null,
                null,
                limit,
                continueToken,
                null,
                null,
                null,
                null,
                null,
                null);
    }

    /**
     * Lists the objects of {@code type} visible from {@code plan}: its own, and its ancestors' unless {@code inherit} is
     * false. Query parameters (PRD-technical.md, Paging and Selectors): {@code labelSelector}, {@code fieldSelector}
     * (system fields and the type's declared {@code indexedFields} only), {@code sort} ({@code -} for descending),
     * {@code limit} (1 to 500, default 100) and {@code continue}. {@code q} is a full-text condition over the type's
     * {@code textFields}: every whole word must occur (case-insensitively). With {@code include=comments} (task only) the
     * comment bodies of a task count too, so a task matches when the words occur across its text and its comments. The
     * response carries the list revision as {@code version}, which informers watch from
     * ({@code watch=true} on the same path, see {@link WatchController}). With {@code subtree=true} the list, the
     * comments it searches and its aggregation cover the plan and all its sub-plans instead of its ancestors.
     */
    @GetMapping
    public ResponseEntity<String> list(
            @PathVariable String plan,
            @PathVariable String type,
            @RequestParam(name = "inherit", required = false) Boolean inheritParam,
            @RequestParam(name = "subtree", defaultValue = "false") boolean subtree,
            @RequestParam(name = "labelSelector", required = false) String labelSelector,
            @RequestParam(name = "fieldSelector", required = false) String fieldSelector,
            @RequestParam(name = "sort", required = false) String sort,
            @RequestParam(name = "q", required = false) String q,
            @RequestParam(name = "include", required = false) String include,
            @RequestParam(name = "limit", defaultValue = "100") int limit,
            @RequestParam(name = "continue", required = false) String continueToken,
            @RequestParam(name = "aggregate", required = false) String aggregate,
            @RequestParam(name = "groupBy", required = false) String groupBy,
            @RequestParam(name = "bucket", required = false) String bucket,
            @RequestParam(name = "timeField", required = false) String timeField,
            @RequestParam(name = "from", required = false) String from,
            @RequestParam(name = "to", required = false) String to) {
        TypeDefinition definition = definitionFor(types, plan, type);
        authorizer.checkList(type, plan);
        boolean inherit = inheritFor(inheritParam, subtree);
        if (aggregate != null) {
            return aggregated(
                    plan,
                    type,
                    definition,
                    inherit,
                    subtree,
                    new AggregateParams(
                            labelSelector,
                            fieldSelector,
                            q,
                            include,
                            aggregate,
                            groupBy,
                            bucket,
                            timeField,
                            from,
                            to,
                            sort,
                            continueToken));
        }
        if (groupBy != null || bucket != null || timeField != null || from != null || to != null) {
            throw new InvalidException("groupBy, bucket, timeField, from and to need aggregate=count");
        }
        if (limit < 1 || limit > MAX_PAGE_SIZE) {
            throw new InvalidException("limit must be between 1 and " + MAX_PAGE_SIZE + ", got " + limit);
        }
        Selectors.FieldSelector fields = Selectors.FieldSelector.parse(fieldSelector);
        List<Selectors.SortKey> keys = Selectors.SortKey.parse(sort);
        checkDeclared(definition, fields, keys);
        TextSearch text = textCondition(plan, type, definition, inherit, subtree, q, include);
        ListQuery query = new ListQuery(
                type,
                null,
                false,
                Selectors.LabelSelector.parse(labelSelector),
                fields,
                keys,
                limit,
                continueToken,
                text);
        ListResult page = select(query, plan, inherit, subtree);
        return pageResponse(page);
    }

    /** The objects of a list: of {@code plan} and all its sub-plans with {@code subtree}, else as inherited or not. */
    private ListResult select(ListQuery query, String plan, boolean inherit, boolean subtree) {
        return subtree ? plans.listSubtree(query, plan) : plans.list(query, plan, inherit);
    }

    /**
     * The inherit flag of a list or watch. {@code subtree=true} selects the plan and all its sub-plans instead, so it is
     * exclusive with {@code inherit=true}; without {@code inherit}, the default is true, or false with a subtree.
     */
    static boolean inheritFor(Boolean inherit, boolean subtree) {
        if (subtree && Boolean.TRUE.equals(inherit)) {
            throw new InvalidException("inherit and subtree are exclusive");
        }
        return inherit == null ? !subtree : inherit;
    }

    /**
     * A page of {@code type} over {@code plan} and all its sub-plans, for the in-process client of operators. Same selectors
     * and paging as {@link #list}; no full-text condition and no aggregation.
     */
    public ResponseEntity<String> listSubtree(
            String plan, String type, String labelSelector, String fieldSelector, int limit, String continueToken) {
        TypeDefinition definition = definitionFor(types, plan, type);
        authorizer.checkList(type, plan);
        if (limit < 1 || limit > MAX_PAGE_SIZE) {
            throw new InvalidException("limit must be between 1 and " + MAX_PAGE_SIZE + ", got " + limit);
        }
        Selectors.FieldSelector fields = Selectors.FieldSelector.parse(fieldSelector);
        checkDeclared(definition, fields, List.of());
        ListResult page = plans.listSubtree(
                new ListQuery(
                        type,
                        null,
                        false,
                        Selectors.LabelSelector.parse(labelSelector),
                        fields,
                        List.of(),
                        limit,
                        continueToken),
                plan);
        return pageResponse(page);
    }

    static ResponseEntity<String> pageResponse(ListResult page) {
        String items = page.items().stream()
                .map(resource -> WebhookSubscriptions.redact(ApiKeys.redact(resource)))
                .map(ResourceCodec::toJson)
                .collect(Collectors.joining(","));
        String next = page.continueToken() == null ? "null" : "\"" + page.continueToken() + "\"";
        String json = "{\"items\":[" + items + "],\"version\":" + page.revision() + ",\"continue\":" + next + "}";
        return ResponseEntity.ok().contentType(MediaType.APPLICATION_JSON).body(json);
    }

    /** The query parameters of an aggregation, as sent (see {@link #aggregated}). */
    private record AggregateParams(
            String labelSelector,
            String fieldSelector,
            String q,
            String include,
            String aggregate,
            String groupBy,
            String bucket,
            String timeField,
            String from,
            String to,
            String sort,
            String continueToken) {}

    /**
     * Counts the resources matching the selectors, {@code q} and {@code include} (the same selection as a list) by
     * {@code groupBy} fields and, with {@code bucket}, by a UTC time bucket of {@code timeField} within {@code from} (inclusive)
     * and {@code to} (exclusive). Only {@code aggregate=count} exists in v1. The response carries the list revision as
     * {@code version}; without a bucket it is {@code groups: [{key, count}]}, with one {@code buckets: [{groupBy, time,
     * count}]}. Paging parameters do not apply.
     */
    private ResponseEntity<String> aggregated(
            String plan,
            String type,
            TypeDefinition definition,
            boolean inherit,
            boolean subtree,
            AggregateParams params) {
        if (!"count".equals(params.aggregate())) {
            throw new InvalidException("aggregate must be count (the only aggregate in v1), got " + params.aggregate());
        }
        if (params.sort() != null || params.continueToken() != null) {
            throw new InvalidException("aggregate does not take sort or continue");
        }
        Aggregation.Request request = Aggregation.Request.parse(
                params.groupBy(), params.bucket(), params.timeField(), params.from(), params.to());
        Selectors.FieldSelector fields = Selectors.FieldSelector.parse(params.fieldSelector());
        // groupBy follows the sort rules: system fields or declared indexed fields, not list paths.
        checkDeclared(
                definition,
                fields,
                request.groupBy().stream()
                        .map(path -> new Selectors.SortKey(path, false))
                        .toList());
        TextSearch text = textCondition(plan, type, definition, inherit, subtree, params.q(), params.include());
        ListResult all = select(
                new ListQuery(
                        type,
                        null,
                        false,
                        Selectors.LabelSelector.parse(params.labelSelector()),
                        fields,
                        List.of(),
                        0,
                        null,
                        text),
                plan,
                inherit,
                subtree);
        Aggregation.Result result = Aggregation.count(request, all.items());
        ObjectNode root = MAPPER.createObjectNode();
        root.put("version", all.revision());
        if (request.bucket() == null) {
            ArrayNode groups = root.putArray("groups");
            for (Aggregation.Count count : result.counts()) {
                ObjectNode group = groups.addObject();
                group.set("key", groupKey(count.groupBy()));
                group.put("count", count.count());
            }
        } else {
            ArrayNode buckets = root.putArray("buckets");
            for (Aggregation.Count count : result.counts()) {
                ObjectNode bucket = buckets.addObject();
                bucket.set("groupBy", groupKey(count.groupBy()));
                bucket.put("time", count.time());
                bucket.put("count", count.count());
            }
        }
        return ResponseEntity.ok().contentType(MediaType.APPLICATION_JSON).body(root.toString());
    }

    private static ObjectNode groupKey(Map<String, JsonNode> values) {
        ObjectNode key = MAPPER.createObjectNode();
        for (Map.Entry<String, JsonNode> entry : values.entrySet()) {
            if (entry.getValue() == null) {
                key.putNull(entry.getKey());
            } else {
                key.set(entry.getKey(), entry.getValue());
            }
        }
        return key;
    }

    /**
     * The full-text condition of a list or aggregation: {@code q} over the type's text fields, widened to the comments of a
     * task with {@code include=comments}.
     */
    private TextSearch textCondition(
            String plan,
            String type,
            TypeDefinition definition,
            boolean inherit,
            boolean subtree,
            String q,
            String include) {
        TextSearch text = TextSearch.parse(q, definition.textFields());
        if (include != null && !include.isBlank()) {
            if (!TaskShow.TASK.equals(type) || !"comments".equals(include.strip())) {
                throw new InvalidException("include on a list accepts only 'comments', and only for type 'task'");
            }
            if (!text.isNone()) {
                text = text.withRelatedTokens(commentTokens(plan, inherit, subtree));
            }
        }
        return text;
    }

    /**
     * The tokens of the comments in the scope of the list (see {@link #select}), grouped by the task they belong to, keyed
     * {@code plan/task-id} (a comment matches only a task of its own plan). Used by {@code q} with
     * {@code include=comments}.
     */
    private Map<String, Set<String>> commentTokens(String plan, boolean inherit, boolean subtree) {
        authorizer.check(TaskShow.COMMENT, Verb.LIST);
        List<String> fields = types.get(TaskShow.COMMENT).textFields();
        Map<String, Set<String>> byTask = new HashMap<>();
        String token = null;
        do {
            ListResult page = select(
                    new ListQuery(
                            TaskShow.COMMENT, null, false, null, null, ListQuery.DEFAULT_SORT, MAX_PAGE_SIZE, token),
                    plan,
                    inherit,
                    subtree);
            for (Resource comment : page.items()) {
                String task = comment.body().path("task").asString("");
                if (!task.isEmpty()) {
                    byTask.computeIfAbsent(comment.plan() + "/" + task, k -> new HashSet<>())
                            .addAll(TextSearch.tokensOf(comment, fields));
                }
            }
            token = page.continueToken();
        } while (token != null);
        return byTask;
    }

    /**
     * Rejects a field selector or sort key that names a body field the type does not declare as indexed. System fields are
     * always available.
     *
     * @throws InvalidException {@code invalid} (400) for an undeclared field
     */
    public static void checkDeclared(
            TypeDefinition definition, Selectors.FieldSelector fields, List<Selectors.SortKey> keys) {
        Set<String> filterable = new HashSet<>(Selectors.systemFields());
        Set<String> sortable = new HashSet<>(Selectors.systemFields());
        for (String declared : definition.indexedFields()) {
            String path = declared.endsWith("[]") ? declared.substring(0, declared.length() - 2) : declared;
            filterable.add(path);
            if (!declared.endsWith("[]")) {
                sortable.add(path);
            }
        }
        for (Selectors.FieldRequirement requirement : fields.requirements()) {
            if (!filterable.contains(requirement.path())) {
                throw new InvalidException("field '" + requirement.path() + "' is not declared as indexed in type '"
                        + definition.name() + "'");
            }
        }
        for (Selectors.SortKey key : keys) {
            if (!sortable.contains(key.path())) {
                throw new InvalidException(
                        "field '" + key.path() + "' cannot be sorted on in type '" + definition.name() + "'");
            }
        }
    }

    private static NotFoundException notFound(String type, String plan, String id) {
        return new NotFoundException(
                "resource not found: " + type + "/" + plan + "/" + id, type + "/" + plan + "/" + id);
    }

    /** Checks the type is served and the plan and id are well-formed; throws otherwise. */
    private void validateRoute(String plan, String type, String id) {
        definitionFor(types, plan, type);
        new ResourceKey(type, plan, id);
    }

    /**
     * The definition of {@code type}, after the scope check: a root-scoped type lives only in the root plan.
     *
     * @throws UnknownTypeException (404) when the type is not registered
     */
    public static TypeDefinition definitionFor(TypeCatalog types, String plan, String type) {
        TypeDefinition definition = types.get(type);
        if (definition.scope() == TypeDefinition.Scope.ROOT && !TypeCatalog.ROOT_PLAN.equals(plan)) {
            throw new InvalidException("type '" + type + "' lives only in the root plan, not in '" + plan + "'");
        }
        return definition;
    }

    private static void checkIdPattern(TypeDefinition definition, String id) {
        if (definition.idPattern() != null && !Pattern.matches(definition.idPattern(), id)) {
            throw new InvalidException(
                    "id '" + id + "' does not match the id pattern of type '" + definition.name() + "'");
        }
    }

    static Map<String, String> labelsOf(ResourceCodec.Input input) {
        return input.labels() == null ? Map.of() : input.labels();
    }

    /**
     * The version a write must find: from {@code If-Match}, or from a {@code version} body member; both must agree.
     *
     * @return the expected version, or null when the request carries no precondition
     */
    static Long expectedVersion(String ifMatch, JsonNode bodyVersion) {
        Long fromHeader = ifMatch == null ? null : parseEtag(ifMatch);
        Long fromBody = null;
        if (bodyVersion != null && !bodyVersion.isNull()) {
            if (!bodyVersion.isIntegralNumber() || !bodyVersion.canConvertToLong()) {
                throw new InvalidException("version must be an integer");
            }
            fromBody = bodyVersion.longValue();
        }
        if (fromHeader != null && fromBody != null && !fromHeader.equals(fromBody)) {
            throw new VersionConflictException("If-Match and the body version differ", null);
        }
        return fromHeader != null ? fromHeader : fromBody;
    }

    /** Parses a quoted version as sent in {@code If-Match}, e.g. {@code "42"}. */
    static long parseEtag(String value) {
        String version = value.trim();
        if (version.length() >= 2 && version.startsWith("\"") && version.endsWith("\"")) {
            version = version.substring(1, version.length() - 1);
        }
        if (!version.matches("\\d{1,18}")) {
            throw new InvalidException("If-Match must be the quoted version of the resource, got " + value);
        }
        return Long.parseLong(version);
    }

    /** A request body that must be one JSON object. */
    static ObjectNode parseObject(byte[] body) {
        if (body == null || body.length == 0) {
            throw new InvalidException("request body must be a JSON object");
        }
        if (body.length > ResourceCodec.DEFAULT_MAX_BODY_BYTES) {
            throw new InvalidException("request body exceeds " + ResourceCodec.DEFAULT_MAX_BODY_BYTES + " bytes");
        }
        JsonNode node;
        try {
            node = MAPPER.readTree(body);
        } catch (JacksonException e) {
            throw new InvalidException("request body is not valid JSON: " + e.getOriginalMessage());
        }
        if (node == null || !node.isObject()) {
            throw new InvalidException("request body must be a JSON object");
        }
        return (ObjectNode) node;
    }

    /**
     * Decodes the {@code {id}} path segment: a name id with {@code /} arrives as {@code %2F}, which Spring hands over still
     * encoded. A malformed escape is returned as is, so that {@link ResourceNames#checkId} rejects it.
     */
    static String pathId(String raw) {
        if (raw.indexOf('%') < 0) {
            return raw;
        }
        try {
            return UriUtils.decode(raw, StandardCharsets.UTF_8);
        } catch (IllegalArgumentException malformed) {
            return raw;
        }
    }

    static URI location(ResourceKey key) {
        // Name ids may contain '/', which must be percent-encoded to stay one path segment (day ids keep their colon).
        String id = key.id().replace("/", "%2F");
        return URI.create("/api/v1/plans/" + key.plan() + "/" + key.type() + "/" + id);
    }

    static ResponseEntity<String> written(HttpStatusCode status, Resource resource, URI location) {
        return written(status, resource, location, null);
    }

    /**
     * Like {@link #written(HttpStatusCode, Resource, URI)}, and when {@code secret} is not null also adds it as the
     * {@code secret} member: the one response that shows a new api-key's secret.
     */
    static ResponseEntity<String> written(HttpStatusCode status, Resource resource, URI location, String secret) {
        ResponseEntity.BodyBuilder response = ResponseEntity.status(status)
                .contentType(MediaType.APPLICATION_JSON)
                .header(HttpHeaders.ETAG, "\"" + resource.version() + "\"");
        if (location != null) {
            response.location(location);
        }
        Resource shown = WebhookSubscriptions.redact(ApiKeys.redact(resource));
        if (secret == null) {
            return response.body(ResourceCodec.toJson(shown));
        }
        ObjectNode node = ResourceCodec.toNode(shown);
        node.put("secret", secret);
        return response.body(node.toString());
    }
}
