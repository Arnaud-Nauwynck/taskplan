package org.taskplan.server.api;

import java.util.List;
import java.util.Set;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.taskplan.server.core.ApiExceptions.InvalidException;
import org.taskplan.server.core.ListQuery;
import org.taskplan.server.core.Plans;
import org.taskplan.server.core.Selectors;
import org.taskplan.server.core.TypeCatalog;
import org.taskplan.server.core.TypeDefinition;
import org.taskplan.server.security.Authorizer;

/**
 * The list of one type across every plan, the list an informer of an operator pairs with the cross-plan watch
 * {@code GET /watch?types=} (see {@link WatchController}). A list of {@code /plans/{plan}/{type}}, even with
 * {@code subtree=true}, sees one plan tree only.
 */
@RestController
public class EveryPlanListController {

    private final TypeCatalog types;
    private final Plans plans;
    private final Authorizer authorizer;

    public EveryPlanListController(TypeCatalog types, Plans plans, Authorizer authorizer) {
        this.types = types;
        this.plans = plans;
        this.authorizer = authorizer;
    }

    /**
     * One page of the objects of {@code type} in every plan of the server, with the list revision. Selectors and paging
     * are those of {@link ResourceController#list}; no sort, full-text condition or aggregation. Plans themselves are
     * listed by {@code GET /plans}. A token pinned to a plan, task or pool may not list across plans (403).
     */
    @GetMapping("/api/v1/resources/{type}")
    public ResponseEntity<String> list(
            @PathVariable String type,
            @RequestParam(name = "labelSelector", required = false) String labelSelector,
            @RequestParam(name = "fieldSelector", required = false) String fieldSelector,
            @RequestParam(name = "limit", defaultValue = "100") int limit,
            @RequestParam(name = "continue", required = false) String continueToken) {
        TypeDefinition definition = types.get(type);
        authorizer.checkList(type, null);
        if (limit < 1 || limit > ResourceController.MAX_PAGE_SIZE) {
            throw new InvalidException(
                    "limit must be between 1 and " + ResourceController.MAX_PAGE_SIZE + ", got " + limit);
        }
        Selectors.FieldSelector fields = Selectors.FieldSelector.parse(fieldSelector);
        fields = QueryRules.checkDeclared(definition, fields, List.of());
        return ResourceController.pageResponse(plans.listEveryPlan(new ListQuery(
                type,
                Set.of(),
                false,
                Selectors.LabelSelector.parse(labelSelector),
                fields,
                List.of(),
                limit,
                continueToken)));
    }
}
