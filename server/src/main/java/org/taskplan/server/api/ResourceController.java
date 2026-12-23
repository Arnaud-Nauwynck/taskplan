package org.taskplan.server.api;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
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
import org.taskplan.server.admission.AdmissionHookRegistry;
import org.taskplan.server.core.ExpiryReaper;
import org.taskplan.server.core.IdGenerator;
import org.taskplan.server.core.IdempotencyCache;
import org.taskplan.server.core.IdempotencyRecords;
import org.taskplan.server.core.ListResult;
import org.taskplan.server.core.Plans;
import org.taskplan.server.core.Resource;
import org.taskplan.server.core.ResourceCodec;
import org.taskplan.server.core.ResourceKey;
import org.taskplan.server.core.ResourceStore;
import org.taskplan.server.core.TypeCatalog;
import org.taskplan.server.operators.webhook.WebhookSubscriptions;
import org.taskplan.server.security.ApiKeys;
import org.taskplan.server.security.Authorizer;
import tools.jackson.databind.node.ObjectNode;

/**
 * The one generic controller for every resource type (PRD.md, Resource model; PRD-technical.md, HTTP conventions). Paths:
 * {@code /api/v1/plans/{plan}/{type}} for create and {@code .../{id}} for get, replace, merge-patch and delete.
 *
 * <p>This is the HTTP layer only: paths, headers, parameters and responses. {@link ResourceWriteService} does the writes
 * and {@link ResourceReadService} the reads.
 *
 * <ul>
 *   <li>Concurrency (PRD.md, C10): replace requires the expected version (an {@code If-Match} header or a {@code version}
 *       body member). Merge-patch takes an optional {@code If-Match}; without it the patch is applied atomically to the
 *       latest version, retrying internally on a concurrent write.
 *   <li>{@code ETag} is the quoted resource version.
 *   <li>Create takes an optional {@code Idempotency-Key}: a retry with the same key, plan, type and body returns the first
 *       result; the same key with a different request is {@code idempotency_mismatch} (422). See {@link IdempotencyCache}.
 *   <li>Authorship is the principal the request authenticated as; writes outside a request use the placeholder
 *       {@code anonymous}.
 * </ul>
 */
@RestController
@RequestMapping("/api/v1/plans/{plan}/{type}")
public class ResourceController {

    /** Request header that makes a create retry-safe. */
    static final String IDEMPOTENCY_KEY = "Idempotency-Key";

    /** Largest page a list request may ask for. */
    public static final int MAX_PAGE_SIZE = QueryRules.MAX_PAGE_SIZE;

    private final TypeCatalog types;
    private final ResourceWriteService writes;
    private final ResourceReadService reads;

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
        this.types = types;
        this.writes =
                new ResourceWriteService(store, ids, types, plans, clock, idempotency, hooks, apiKeys, authorizer);
        this.reads = new ResourceReadService(types, plans, authorizer, expiryReaper);
    }

    @PostMapping
    public ResponseEntity<String> create(
            @PathVariable String plan,
            @PathVariable String type,
            @RequestHeader(name = IDEMPOTENCY_KEY, required = false) String idempotencyKey,
            @RequestParam(name = "dryRun", defaultValue = "false") boolean dryRun,
            @RequestBody byte[] body) {
        ResourceWriteService.Created created = writes.create(plan, type, idempotencyKey, dryRun, body);
        return written(
                HttpStatus.CREATED, created.resource(), location(ResourceKey.of(created.resource())), created.secret());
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
        ResourceReadService.Found found = reads.get(plan, type, id, include);
        if (found.document() == null) {
            return written(HttpStatus.OK, found.resource(), null);
        }
        return ResponseEntity.ok()
                .contentType(MediaType.APPLICATION_JSON)
                .header(HttpHeaders.ETAG, "\"" + found.resource().version() + "\"")
                .body(found.document());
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
        return written(HttpStatus.OK, writes.replace(plan, type, id, ifMatch, dryRun, body), null);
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
        return written(HttpStatus.OK, writes.patch(plan, type, id, ifMatch, dryRun, body), null);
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
        ResourceWriteService.Deleted deleted = writes.delete(plan, type, id, ifMatch, dryRun, propagation, force);
        return written(deleted.pending() ? HttpStatus.ACCEPTED : HttpStatus.OK, deleted.resource(), null);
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
        ResourceReadService.Listing listing = reads.list(
                plan,
                type,
                new ResourceReadService.ListParams(
                        inheritParam,
                        subtree,
                        labelSelector,
                        fieldSelector,
                        sort,
                        q,
                        include,
                        limit,
                        continueToken,
                        aggregate,
                        groupBy,
                        bucket,
                        timeField,
                        from,
                        to));
        return switch (listing) {
            case ResourceReadService.Page page -> pageResponse(page.result());
            case ResourceReadService.Counts counts -> json(counts.document());
        };
    }

    /**
     * A page of {@code type} over {@code plan} and all its sub-plans, for the in-process client of operators. Same selectors
     * and paging as {@link #list}; no full-text condition and no aggregation.
     */
    public ResponseEntity<String> listSubtree(
            String plan, String type, String labelSelector, String fieldSelector, int limit, String continueToken) {
        return pageResponse(reads.listSubtree(plan, type, labelSelector, fieldSelector, limit, continueToken));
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

    private static ResponseEntity<String> json(ObjectNode document) {
        return ResponseEntity.ok().contentType(MediaType.APPLICATION_JSON).body(document.toString());
    }

    /** Checks the type is served and the plan and id are well-formed; throws otherwise. */
    private void validateRoute(String plan, String type, String id) {
        QueryRules.definitionFor(types, plan, type);
        new ResourceKey(type, plan, id);
    }

    /**
     * Decodes the {@code {id}} path segment: a name id with {@code /} arrives as {@code %2F}, which Spring hands over still
     * encoded. A malformed escape is returned as is, so that {@link org.taskplan.server.core.ResourceNames#checkId}
     * rejects it.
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
