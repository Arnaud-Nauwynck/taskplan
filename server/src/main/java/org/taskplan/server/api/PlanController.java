package org.taskplan.server.api;

import java.net.URI;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.stream.Collectors;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.taskplan.server.core.ApiExceptions.InvalidException;
import org.taskplan.server.core.ApiExceptions.NotFoundException;
import org.taskplan.server.core.ApiExceptions.PlanNotEmptyException;
import org.taskplan.server.core.ListQuery;
import org.taskplan.server.core.ListResult;
import org.taskplan.server.core.PlanPath;
import org.taskplan.server.core.Plans;
import org.taskplan.server.core.Resource;
import org.taskplan.server.core.ResourceCodec;
import org.taskplan.server.core.ResourceKey;
import org.taskplan.server.core.ResourceNames;
import org.taskplan.server.core.ResourceStore;
import org.taskplan.server.core.Selectors.SortKey;
import org.taskplan.server.security.Authorizer;
import org.taskplan.server.security.Verb;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * The plan collection {@code /api/v1/plans} (PRD.md, Built-in type: plan). A plan is created under an existing parent and
 * can be deleted only when empty. Plans are not nested under a plan path, so they have their own routes.
 */
@RestController
@RequestMapping("/api/v1/plans")
public class PlanController {

    /** Largest page of {@link #list}; the same bound as the resource lists. */
    static final int MAX_PAGE_SIZE = 500;

    private final ResourceStore store;
    private final Plans plans;
    private final Clock clock;
    private final Authorizer authorizer;

    public PlanController(ResourceStore store, Plans plans, Clock clock, Authorizer authorizer) {
        this.store = store;
        this.plans = plans;
        this.clock = clock;
        this.authorizer = authorizer;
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
     * parent to check.
     */
    @PostMapping
    public ResponseEntity<String> create(@RequestBody byte[] body) {
        authorizer.checkWrite(Plans.TYPE, Verb.CREATE);
        ObjectNode node = RequestBodies.parseObject(body);
        JsonNode requested = node.remove("id");
        if (requested == null || !requested.isString()) {
            throw new InvalidException("a plan needs a string id: its dotted path");
        }
        String id = ResourceNames.checkPlan(requested.stringValue());
        PlanPath.parent(id).ifPresent(plans::requireExists);
        plans.requireNotTerminating(id);
        ResourceCodec.Input input = ResourceCodec.parseInput(node);
        ResourceCodec.checkExpireTime(input.expireTime());
        Instant now = clock.instant();
        Resource created = store.create(new Resource(
                Plans.TYPE,
                id,
                id,
                0,
                now,
                now,
                RequestActor.actor(),
                RequestActor.actor(),
                WriteAdmission.labelsOf(input),
                input.expireTime(),
                input.body()));
        // A plan has its own route: its location is /api/v1/plans/{plan}, not a nested resource path.
        return ResourceController.written(HttpStatus.CREATED, created, URI.create("/api/v1/plans/" + id));
    }

    @GetMapping("/{plan}")
    public ResponseEntity<String> get(@PathVariable String plan) {
        authorizer.check(Plans.TYPE, Verb.GET);
        return ResourceController.written(HttpStatus.OK, existing(plan), null);
    }

    /**
     * Deletes a plan. An empty plan is removed in the request (200). A plan with sub-plans or resources is refused (409)
     * unless {@code cascade=true}, which needs the admin role: the plan gets its {@code deletionTime}, becomes terminating
     * (creates in its subtree are refused with 409 {@code plan_terminating}) and the request answers 202. The garbage
     * collector then deletes the subtree and removes the plan (PRD.md, Garbage collection).
     */
    @DeleteMapping("/{plan}")
    public ResponseEntity<String> delete(
            @PathVariable String plan, @RequestParam(name = "cascade", defaultValue = "false") boolean cascade) {
        authorizer.checkWrite(Plans.TYPE, Verb.DELETE);
        Resource last = existing(plan);
        if (PlanPath.ROOT.equals(plan)) {
            throw new InvalidException("the server root plan cannot be deleted");
        }
        if (!plans.hasContents(plan)) {
            store.delete(ResourceKey.of(last), null);
            return ResourceController.written(HttpStatus.OK, last, null);
        }
        if (!cascade) {
            throw new PlanNotEmptyException(plan);
        }
        authorizer.checkAllTypes(Verb.DELETE);
        if (last.isDeleting()) {
            return ResourceController.written(HttpStatus.ACCEPTED, last, null);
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
        return ResourceController.written(HttpStatus.ACCEPTED, store.update(terminating, last.version()), null);
    }

    private Resource existing(String plan) {
        ResourceNames.checkPlan(plan);
        return plans.find(plan).orElseThrow(() -> new NotFoundException("plan '" + plan + "' does not exist", null));
    }
}
