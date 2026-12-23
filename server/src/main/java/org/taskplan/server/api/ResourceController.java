package org.taskplan.server.api;

import java.net.URI;
import java.time.Clock;
import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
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
import org.taskplan.server.core.ApiExceptions.IdempotencyMismatchException;
import org.taskplan.server.core.ApiExceptions.InvalidException;
import org.taskplan.server.core.ApiExceptions.NotFoundException;
import org.taskplan.server.core.ApiExceptions.VersionConflictException;
import org.taskplan.server.core.IdGenerator;
import org.taskplan.server.core.IdempotencyCache;
import org.taskplan.server.core.ListQuery;
import org.taskplan.server.core.ListResult;
import org.taskplan.server.core.MergePatch;
import org.taskplan.server.core.Plans;
import org.taskplan.server.core.Resource;
import org.taskplan.server.core.ResourceCodec;
import org.taskplan.server.core.ResourceKey;
import org.taskplan.server.core.ResourceNames;
import org.taskplan.server.core.ResourceStore;
import org.taskplan.server.core.Selectors;
import org.taskplan.server.core.TypeCatalog;
import org.taskplan.server.core.TypeDefinition;
import org.taskplan.server.core.TypeDefinition.IdStrategy;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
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
 *   <li>Authorship is a placeholder ({@value #ANONYMOUS}) until the security epic (taskplan-dxp) provides principals.
 * </ul>
 */
@RestController
@RequestMapping("/api/v1/plans/{plan}/{type}")
public class ResourceController {

    /** Principal recorded on writes until authentication exists. */
    static final String ANONYMOUS = "anonymous";

    /** Request header that makes a create retry-safe. */
    static final String IDEMPOTENCY_KEY = "Idempotency-Key";

    /** Largest page a list request may ask for. */
    static final int MAX_PAGE_SIZE = 500;

    /** Attempts of an unconditional merge-patch before it reports a conflict. */
    static final int MAX_PATCH_ATTEMPTS = 10;

    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    private final ResourceStore store;
    private final IdGenerator ids;
    private final TypeCatalog types;
    private final Plans plans;
    private final Clock clock;
    private final IdempotencyCache idempotency;

    public ResourceController(
            ResourceStore store,
            IdGenerator ids,
            TypeCatalog types,
            Plans plans,
            Clock clock,
            IdempotencyCache idempotency) {
        this.store = store;
        this.ids = ids;
        this.types = types;
        this.plans = plans;
        this.clock = clock;
        this.idempotency = idempotency;
    }

    @PostMapping
    public ResponseEntity<String> create(
            @PathVariable String plan,
            @PathVariable String type,
            @RequestHeader(name = IDEMPOTENCY_KEY, required = false) String idempotencyKey,
            @RequestBody byte[] body) {
        ResourceNames.checkPlan(plan);
        TypeDefinition definition = definitionFor(types, plan, type);
        plans.requireExists(plan);
        ObjectNode node = parseObject(body);
        if (idempotencyKey == null) {
            return createdResponse(createResource(plan, type, definition, node));
        }
        String key = checkIdempotencyKey(idempotencyKey);
        String fingerprint = IdempotencyCache.fingerprint(plan, type, node.toString());
        // Held across check and create, so two concurrent requests with one key cannot both create.
        synchronized (idempotency) {
            Optional<IdempotencyCache.Entry> first = idempotency.find(ANONYMOUS, key);
            if (first.isPresent()) {
                if (!first.get().fingerprint().equals(fingerprint)) {
                    throw new IdempotencyMismatchException(key);
                }
                return createdResponse(first.get().resource());
            }
            Resource created = createResource(plan, type, definition, node);
            idempotency.record(ANONYMOUS, key, fingerprint, created);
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

    private static ResponseEntity<String> createdResponse(Resource created) {
        return written(HttpStatus.CREATED, created, location(ResourceKey.of(created)));
    }

    /** Validates and stores a new resource from a parsed create body; {@code node} is consumed. */
    private Resource createResource(String plan, String type, TypeDefinition definition, ObjectNode node) {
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
        String id = requestedId != null ? requestedId : ids.nextId();
        ResourceKey key = new ResourceKey(type, plan, id);
        if (requestedId != null) {
            checkIdPattern(definition, requestedId);
            // Day ids are unique by construction; name ids must be unique across the plan tree.
            plans.requireUniqueInTree(type, plan, id);
        }
        Instant now = clock.instant();
        Resource candidate = new Resource(
                type,
                plan,
                key.id(),
                0,
                now,
                now,
                ANONYMOUS,
                ANONYMOUS,
                labelsOf(input),
                input.expireTime(),
                input.body());
        types.validateBody(type, candidate.body());
        if (type.equals(TypeCatalog.DEFINITION_TYPE)) {
            types.validateCreate(candidate, false);
        }
        return store.create(candidate);
    }

    @GetMapping("/{id}")
    public ResponseEntity<String> get(@PathVariable String plan, @PathVariable String type, @PathVariable String id) {
        validateRoute(plan, type, id);
        plans.requireExists(plan);
        Resource found = plans.findVisible(type, plan, id).orElseThrow(() -> notFound(type, plan, id));
        return written(HttpStatus.OK, found, null);
    }

    @PutMapping("/{id}")
    public ResponseEntity<String> replace(
            @PathVariable String plan,
            @PathVariable String type,
            @PathVariable String id,
            @RequestHeader(name = HttpHeaders.IF_MATCH, required = false) String ifMatch,
            @RequestBody byte[] body) {
        validateRoute(plan, type, id);
        ObjectNode node = parseObject(body);
        Long expected = expectedVersion(ifMatch, node.remove("version"));
        if (expected == null) {
            throw new InvalidException("replace needs the expected version: an If-Match header or a version member");
        }
        ResourceCodec.Input input = ResourceCodec.parseInput(node);
        Resource current = plans.findWritable(type, plan, id);
        Instant now = clock.instant();
        Resource candidate = new Resource(
                type,
                plan,
                id,
                current.version(),
                current.createdTime(),
                now,
                current.createdBy(),
                ANONYMOUS,
                labelsOf(input),
                input.expireTime(),
                input.body());
        types.validateBody(type, candidate.body());
        if (type.equals(TypeCatalog.DEFINITION_TYPE)) {
            types.validateUpdate(current, candidate);
        }
        Resource replaced = store.update(candidate, expected);
        return written(HttpStatus.OK, replaced, null);
    }

    @PatchMapping(value = "/{id}", consumes = "application/merge-patch+json")
    public ResponseEntity<String> patch(
            @PathVariable String plan,
            @PathVariable String type,
            @PathVariable String id,
            @RequestHeader(name = HttpHeaders.IF_MATCH, required = false) String ifMatch,
            @RequestBody byte[] body) {
        validateRoute(plan, type, id);
        ObjectNode patch = parseObject(body);
        for (String field : patch.propertyNames()) {
            if (Resource.SERVER_FIELDS.contains(field)) {
                throw new InvalidException("field '" + field + "' is set by the server and cannot be patched");
            }
        }
        Long expected = ifMatch == null ? null : parseEtag(ifMatch);
        for (int attempt = 1; ; attempt++) {
            Resource current = plans.findWritable(type, plan, id);
            Resource patched = applyPatch(current, patch, clock.instant());
            types.validateBody(type, patched.body());
            if (type.equals(TypeCatalog.DEFINITION_TYPE)) {
                types.validateUpdate(current, patched);
            }
            try {
                return written(
                        HttpStatus.OK, store.update(patched, expected == null ? current.version() : expected), null);
            } catch (VersionConflictException conflict) {
                // With an If-Match the conflict is the answer; without one, re-read the latest version and merge again.
                if (expected != null || attempt >= MAX_PATCH_ATTEMPTS) {
                    throw conflict;
                }
            }
        }
    }

    @DeleteMapping("/{id}")
    public ResponseEntity<String> delete(
            @PathVariable String plan,
            @PathVariable String type,
            @PathVariable String id,
            @RequestHeader(name = HttpHeaders.IF_MATCH, required = false) String ifMatch) {
        validateRoute(plan, type, id);
        Long expected = ifMatch == null ? null : parseEtag(ifMatch);
        Resource last = plans.findWritable(type, plan, id);
        if (type.equals(TypeCatalog.DEFINITION_TYPE)) {
            types.validateDelete(last);
        }
        store.delete(ResourceKey.of(last), expected);
        return written(HttpStatus.OK, last, null);
    }

    /** Merge-patches the body, labels and expireTime of {@code current}; the result keeps the stored identity. */
    private Resource applyPatch(Resource current, ObjectNode patch, Instant now) {
        ObjectNode bodyPatch = MAPPER.createObjectNode();
        Map<String, String> labels = current.labels();
        Instant expireTime = current.expireTime();
        for (Map.Entry<String, JsonNode> field : patch.properties()) {
            switch (field.getKey()) {
                case "labels" -> labels = patchLabels(current.labels(), field.getValue());
                case "expireTime" ->
                    expireTime =
                            field.getValue().isNull() ? null : ResourceCodec.parseTime(field.getValue(), "expireTime");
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
                ANONYMOUS,
                labels,
                expireTime,
                merged);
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

    /**
     * Lists the objects of {@code type} visible from {@code plan}: its own, and its ancestors' unless {@code inherit} is
     * false. Query parameters (PRD-technical.md, Paging and Selectors): {@code labelSelector}, {@code fieldSelector}
     * (system fields and the type's declared {@code indexedFields} only), {@code sort} ({@code -} for descending),
     * {@code limit} (1 to 500, default 100) and {@code continue}. The response carries the list revision as
     * {@code version}, which informers watch from
     * ({@code watch=true} on the same path, see {@link WatchController}).
     */
    @GetMapping
    public ResponseEntity<String> list(
            @PathVariable String plan,
            @PathVariable String type,
            @RequestParam(name = "inherit", defaultValue = "true") boolean inherit,
            @RequestParam(name = "labelSelector", required = false) String labelSelector,
            @RequestParam(name = "fieldSelector", required = false) String fieldSelector,
            @RequestParam(name = "sort", required = false) String sort,
            @RequestParam(name = "limit", defaultValue = "100") int limit,
            @RequestParam(name = "continue", required = false) String continueToken) {
        TypeDefinition definition = definitionFor(types, plan, type);
        if (limit < 1 || limit > MAX_PAGE_SIZE) {
            throw new InvalidException("limit must be between 1 and " + MAX_PAGE_SIZE + ", got " + limit);
        }
        Selectors.FieldSelector fields = Selectors.FieldSelector.parse(fieldSelector);
        List<Selectors.SortKey> keys = Selectors.SortKey.parse(sort);
        checkDeclared(definition, fields, keys);
        ListResult page = plans.list(
                new ListQuery(
                        type,
                        null,
                        false,
                        Selectors.LabelSelector.parse(labelSelector),
                        fields,
                        keys,
                        limit,
                        continueToken),
                plan,
                inherit);
        String items = page.items().stream().map(ResourceCodec::toJson).collect(Collectors.joining(","));
        String next = page.continueToken() == null ? "null" : "\"" + page.continueToken() + "\"";
        String json = "{\"items\":[" + items + "],\"version\":" + page.revision() + ",\"continue\":" + next + "}";
        return ResponseEntity.ok().contentType(MediaType.APPLICATION_JSON).body(json);
    }

    /**
     * Rejects a field selector or sort key that names a body field the type does not declare as indexed. System fields are
     * always available.
     *
     * @throws InvalidException {@code invalid} (400) for an undeclared field
     */
    static void checkDeclared(TypeDefinition definition, Selectors.FieldSelector fields, List<Selectors.SortKey> keys) {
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
    static TypeDefinition definitionFor(TypeCatalog types, String plan, String type) {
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

    static URI location(ResourceKey key) {
        return URI.create("/api/v1/plans/" + key.plan() + "/" + key.type() + "/" + key.id());
    }

    static ResponseEntity<String> written(HttpStatusCode status, Resource resource, URI location) {
        ResponseEntity.BodyBuilder response = ResponseEntity.status(status)
                .contentType(MediaType.APPLICATION_JSON)
                .header(HttpHeaders.ETAG, "\"" + resource.version() + "\"");
        if (location != null) {
            response.location(location);
        }
        return response.body(ResourceCodec.toJson(resource));
    }
}
