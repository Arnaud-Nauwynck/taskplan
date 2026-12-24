package org.taskplan.server.api;

import java.net.URI;
import java.time.Clock;
import java.util.List;
import java.util.stream.Collectors;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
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
import org.taskplan.server.admission.AdmissionHookRegistry;
import org.taskplan.server.core.ApiExceptions.InvalidException;
import org.taskplan.server.core.ApiExceptions.NotFoundException;
import org.taskplan.server.core.IdGenerator;
import org.taskplan.server.core.IdempotencyRecords;
import org.taskplan.server.core.ListQuery;
import org.taskplan.server.core.ListResult;
import org.taskplan.server.core.Plans;
import org.taskplan.server.core.Resource;
import org.taskplan.server.core.ResourceCodec;
import org.taskplan.server.core.ResourceNames;
import org.taskplan.server.core.ResourceStore;
import org.taskplan.server.core.Selectors.SortKey;
import org.taskplan.server.core.TypeCatalog;
import org.taskplan.server.security.ApiKeys;
import org.taskplan.server.security.Authorizer;
import org.taskplan.server.security.Verb;

/**
 * The plan collection {@code /api/v1/plans} (PRD.md, Built-in type: plan). A plan is created under an existing parent.
 * Plans are not nested under a plan path, so they have their own routes; the writes go through
 * {@link ResourceWriteService}, like those of any resource.
 */
@RestController
@RequestMapping("/api/v1/plans")
public class PlanController {

    /** Largest page of {@link #list}; the same bound as the resource lists. */
    static final int MAX_PAGE_SIZE = 500;

    private final ResourceStore store;
    private final Plans plans;
    private final Authorizer authorizer;
    private final ResourceWriteService writes;

    public PlanController(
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
        this.plans = plans;
        this.authorizer = authorizer;
        this.writes =
                new ResourceWriteService(store, ids, types, plans, clock, idempotency, hooks, apiKeys, authorizer);
    }

    /**
     * Lists the plans, one page at a time, ordered by id (the dotted path), so a client can show the real plan tree. The
     * response has the list envelope: {@code items}, {@code version} (the store revision) and {@code continue} (the token of
     * the next page, or null on the last one).
     */
    @GetMapping
    public ResponseEntity<String> list(
            @RequestParam(name = "limit", defaultValue = "100") int limit,
            @RequestParam(name = "continue", required = false) String continueToken) {
        // A token pinned by any constraint is refused the plan type (Authorizer.allows), so only unpinned tokens list.
        authorizer.check(Plans.TYPE, Verb.LIST);
        if (limit < 1 || limit > MAX_PAGE_SIZE) {
            throw new InvalidException("limit must be between 1 and " + MAX_PAGE_SIZE + ", got " + limit);
        }
        ListResult page = store.list(new ListQuery(
                Plans.TYPE, null, false, null, null, List.of(new SortKey("id", false)), limit, continueToken));
        String items = page.items().stream().map(ResourceCodec::toJson).collect(Collectors.joining(","));
        String next = page.continueToken() == null ? "null" : "\"" + page.continueToken() + "\"";
        String json = "{\"items\":[" + items + "],\"version\":" + page.revision() + ",\"continue\":" + next + "}";
        return ResponseEntity.ok().contentType(MediaType.APPLICATION_JSON).body(json);
    }

    /**
     * Creates a plan. The body carries the id as a dotted path; its parent must already exist, a top-level plan has no
     * parent to check. Takes {@code dryRun} and {@code Idempotency-Key} like any create.
     */
    @PostMapping
    public ResponseEntity<String> create(
            @RequestHeader(name = ResourceController.IDEMPOTENCY_KEY, required = false) String idempotencyKey,
            @RequestParam(name = "dryRun", defaultValue = "false") boolean dryRun,
            @RequestBody byte[] body) {
        Resource created = writes.createPlan(idempotencyKey, dryRun, body).resource();
        // A plan has its own route: its location is /api/v1/plans/{plan}, not a nested resource path.
        return ResourceController.written(HttpStatus.CREATED, created, URI.create("/api/v1/plans/" + created.id()));
    }

    @GetMapping("/{plan}")
    public ResponseEntity<String> get(@PathVariable String plan) {
        authorizer.check(Plans.TYPE, Verb.GET);
        return ResourceController.written(HttpStatus.OK, existing(plan), null);
    }

    /** Replaces a plan; needs the expected version, as for any resource. */
    @PutMapping("/{plan}")
    public ResponseEntity<String> replace(
            @PathVariable String plan,
            @RequestHeader(name = HttpHeaders.IF_MATCH, required = false) String ifMatch,
            @RequestParam(name = "dryRun", defaultValue = "false") boolean dryRun,
            @RequestBody byte[] body) {
        ResourceNames.checkPlan(plan);
        Resource stored = writes.replace(plan, Plans.TYPE, plan, ifMatch, dryRun, body);
        return ResourceController.written(HttpStatus.OK, stored, null);
    }

    /** Merge-patches a plan, e.g. its labels. */
    @PatchMapping(value = "/{plan}", consumes = "application/merge-patch+json")
    public ResponseEntity<String> patch(
            @PathVariable String plan,
            @RequestHeader(name = HttpHeaders.IF_MATCH, required = false) String ifMatch,
            @RequestParam(name = "dryRun", defaultValue = "false") boolean dryRun,
            @RequestBody byte[] body) {
        ResourceNames.checkPlan(plan);
        Resource stored = writes.patch(plan, Plans.TYPE, plan, ifMatch, dryRun, body);
        return ResourceController.written(HttpStatus.OK, stored, null);
    }

    /** A delete without {@code If-Match} or dry run (the in-process client's form). */
    public ResponseEntity<String> delete(String plan, boolean cascade) {
        return delete(plan, cascade, null, false);
    }

    /**
     * Deletes a plan. An empty plan without finalizers is removed in the request (200). A plan with sub-plans or
     * resources is refused (409) unless {@code cascade=true}, which needs the admin role: the plan gets its
     * {@code deletionTime}, becomes terminating (creates in its subtree are refused with 409 {@code plan_terminating})
     * and the request answers 202. The garbage collector then deletes the subtree and removes the plan (PRD.md, Garbage
     * collection). An empty plan with finalizers answers 202 too, and goes once they are removed.
     */
    @DeleteMapping("/{plan}")
    public ResponseEntity<String> delete(
            @PathVariable String plan,
            @RequestParam(name = "cascade", defaultValue = "false") boolean cascade,
            @RequestHeader(name = HttpHeaders.IF_MATCH, required = false) String ifMatch,
            @RequestParam(name = "dryRun", defaultValue = "false") boolean dryRun) {
        ResourceWriteService.Deleted deleted = writes.deletePlan(plan, cascade, ifMatch, dryRun);
        return ResourceController.written(
                deleted.pending() ? HttpStatus.ACCEPTED : HttpStatus.OK, deleted.resource(), null);
    }

    private Resource existing(String plan) {
        ResourceNames.checkPlan(plan);
        return plans.find(plan).orElseThrow(() -> new NotFoundException("plan '" + plan + "' does not exist", null));
    }
}
