package org.taskplan.server.api;

import java.time.Clock;
import java.time.Instant;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.taskplan.server.core.ApiExceptions.ForbiddenException;
import org.taskplan.server.core.ApiExceptions.InvalidException;
import org.taskplan.server.core.ApiExceptions.NotFoundException;
import org.taskplan.server.core.ApiExceptions.PlanNotEmptyException;
import org.taskplan.server.core.PlanPath;
import org.taskplan.server.core.Plans;
import org.taskplan.server.core.Resource;
import org.taskplan.server.core.ResourceCodec;
import org.taskplan.server.core.ResourceKey;
import org.taskplan.server.core.ResourceNames;
import org.taskplan.server.core.ResourceStore;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * The plan collection {@code /api/v1/plans} (PRD.md, Built-in type: plan). A plan is created under an existing parent and
 * can be deleted only when empty. Plans are not nested under a plan path, so they have their own routes.
 */
@RestController
@RequestMapping("/api/v1/plans")
public class PlanController {

    private final ResourceStore store;
    private final Plans plans;
    private final Clock clock;

    public PlanController(ResourceStore store, Plans plans, Clock clock) {
        this.store = store;
        this.plans = plans;
        this.clock = clock;
    }

    /**
     * Creates a plan. The body carries the id as a dotted path; its parent must already exist, a top-level plan has no
     * parent to check.
     */
    @PostMapping
    public ResponseEntity<String> create(@RequestBody byte[] body) {
        ObjectNode node = ResourceController.parseObject(body);
        JsonNode requested = node.remove("id");
        if (requested == null || !requested.isString()) {
            throw new InvalidException("a plan needs a string id: its dotted path");
        }
        String id = ResourceNames.checkPlan(requested.stringValue());
        PlanPath.parent(id).ifPresent(plans::requireExists);
        ResourceCodec.Input input = ResourceCodec.parseInput(node);
        Instant now = clock.instant();
        Resource created = store.create(new Resource(
                Plans.TYPE,
                id,
                id,
                0,
                now,
                now,
                ResourceController.ANONYMOUS,
                ResourceController.ANONYMOUS,
                ResourceController.labelsOf(input),
                input.expireTime(),
                input.body()));
        return ResourceController.written(
                HttpStatus.CREATED, created, ResourceController.location(ResourceKey.of(created)));
    }

    @GetMapping("/{plan}")
    public ResponseEntity<String> get(@PathVariable String plan) {
        return ResourceController.written(HttpStatus.OK, existing(plan), null);
    }

    /**
     * Deletes an empty plan. A plan with sub-plans or resources is refused (409) unless {@code cascade=true}, which needs
     * the admin role; roles do not exist yet, so the cascade is refused (403) until the security epic lands.
     */
    @DeleteMapping("/{plan}")
    public ResponseEntity<String> delete(
            @PathVariable String plan, @RequestParam(name = "cascade", defaultValue = "false") boolean cascade) {
        Resource last = existing(plan);
        if (plans.hasContents(plan)) {
            if (cascade) {
                throw new ForbiddenException(
                        "cascading delete needs the admin role; authentication is not implemented yet (taskplan-dxp)");
            }
            throw new PlanNotEmptyException(plan);
        }
        store.delete(ResourceKey.of(last), null);
        return ResourceController.written(HttpStatus.OK, last, null);
    }

    private Resource existing(String plan) {
        ResourceNames.checkPlan(plan);
        return plans.find(plan).orElseThrow(() -> new NotFoundException("plan '" + plan + "' does not exist", null));
    }
}
