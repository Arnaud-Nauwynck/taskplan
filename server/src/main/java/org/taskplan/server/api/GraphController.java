package org.taskplan.server.api;

import java.time.Clock;
import java.time.Instant;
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
 * {@code GET /api/v1/plans/{plan}/graph}: the nodes and edges of a plan subtree, or of the neighbourhood of one task (see
 * {@link TaskGraph}). Reading needs the {@code get} verb on {@code task}; tasks the token may not read are left out.
 */
@RestController
@RequestMapping("/api/v1/plans/{plan}")
public class GraphController {

    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    private final Plans plans;
    private final DagIndex index;
    private final Authorizer authorizer;
    private final Clock clock;

    public GraphController(Plans plans, DagIndex index, Authorizer authorizer, Clock clock) {
        this.plans = plans;
        this.index = index;
        this.authorizer = authorizer;
        this.clock = clock;
    }

    @GetMapping("/graph")
    public ResponseEntity<String> graph(
            @PathVariable String plan,
            @RequestParam(name = "root", required = false) String root,
            @RequestParam(name = "depth", required = false) String depth,
            @RequestParam(name = "direction", required = false) String direction,
            @RequestParam(name = "include", required = false) String include) {
        authorizer.check(TaskGraph.TASK, Verb.GET);
        TaskGraph.Options options = TaskGraph.Options.parse(depth, direction, include);
        plans.requireExists(plan);
        DagIndex.TaskNode rootNode = root == null ? null : resolveRoot(plan, root);
        ObjectNode doc = new TaskGraph(index, this::admits, Instant.now(clock), TaskGraph.MAX_NODES)
                .document(plan, rootNode, options);
        return ResponseEntity.status(HttpStatus.OK)
                .contentType(MediaType.APPLICATION_JSON)
                .body(MAPPER.writeValueAsString(doc));
    }

    /**
     * The root task: from the index, else a point read (the index may lag the store). It must be in the scope of {@code plan}
     * and readable by the caller.
     */
    private DagIndex.TaskNode resolveRoot(String plan, String id) {
        new ResourceKey(TaskGraph.TASK, plan, id);
        DagIndex.TaskNode node = index.task(id)
                .filter(found -> TaskGraph.inScope(found.resource().plan(), plan))
                .or(() -> plans.findVisible(TaskGraph.TASK, plan, id).map(DagIndex::toNode))
                .orElseThrow(() -> new NotFoundException(
                        "resource not found: task/" + plan + "/" + id, "task/" + plan + "/" + id));
        Resource resource = node.resource();
        authorizer.checkResource(TaskGraph.TASK, Verb.GET, resource.plan(), resource.id(), resource.body(), true);
        return node;
    }

    /** Whether the current token may read {@code resource}; a refusal is not an error here, the task is just left out. */
    private boolean admits(Resource resource) {
        try {
            authorizer.checkResource(TaskGraph.TASK, Verb.GET, resource.plan(), resource.id(), resource.body(), true);
            return true;
        } catch (ForbiddenException refused) {
            return false;
        }
    }
}
