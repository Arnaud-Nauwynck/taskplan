package org.taskplan.server.api;

import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.taskplan.server.core.ApiExceptions.ForbiddenException;
import org.taskplan.server.core.ApiExceptions.NotFoundException;
import org.taskplan.server.core.Plans;
import org.taskplan.server.core.Resource;
import org.taskplan.server.core.ResourceKey;
import org.taskplan.server.operators.ready.DagIndex;
import org.taskplan.server.security.Authorizer;
import org.taskplan.server.security.Verb;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * {@code GET /api/v1/plans/{plan}/task/{id}/context}: the outputs of the preceding tasks of a task (PRD.md, Context query).
 * A read of the task itself needs the {@code get} verb on {@code task}; the predecessors and parents it reports are read
 * under the same token constraints, and the ones it may not read are left out.
 */
@RestController
@RequestMapping("/api/v1/plans/{plan}/task")
public class TaskContextController {

    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    private final Plans plans;
    private final DagIndex index;
    private final Authorizer authorizer;

    public TaskContextController(Plans plans, DagIndex index, Authorizer authorizer) {
        this.plans = plans;
        this.index = index;
        this.authorizer = authorizer;
    }

    @GetMapping("/{id}/context")
    public ResponseEntity<String> context(
            @PathVariable String plan,
            @PathVariable String id,
            @RequestParam(name = "depth", required = false) String depth,
            @RequestParam(name = "parents", required = false) String parents,
            @RequestParam(name = "status", required = false) String status,
            @RequestParam(name = "maxChars", required = false) String maxChars) {
        authorizer.check(TaskContext.TASK, Verb.GET);
        new ResourceKey(TaskContext.TASK, plan, id);
        TaskContext.Options options = TaskContext.Options.parse(depth, parents, status, maxChars);
        plans.requireExists(plan);
        Resource task = plans.findVisible(TaskContext.TASK, plan, id)
                .orElseThrow(() -> new NotFoundException(
                        "resource not found: task/" + plan + "/" + id, "task/" + plan + "/" + id));
        authorizer.checkResource(TaskContext.TASK, Verb.GET, plan, id, task.body(), true);
        ObjectNode doc = new TaskContext(plans, index, this::admits).document(task, plan, options);
        return ResponseEntity.status(HttpStatus.OK)
                .contentType(MediaType.APPLICATION_JSON)
                .body(MAPPER.writeValueAsString(doc));
    }

    /** Whether the current token may read {@code resource}; a refusal is not an error here, the resource is just left out. */
    private boolean admits(Resource resource) {
        try {
            authorizer.checkResource(TaskContext.TASK, Verb.GET, resource.plan(), resource.id(), resource.body(), true);
            return true;
        } catch (ForbiddenException refused) {
            return false;
        }
    }
}
