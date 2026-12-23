package org.taskplan.server.core;

/**
 * Identity of a resource: type, plan and id. Unique within a root plan tree for name-id types (PRD.md, no shadowing).
 *
 * @param type resource type
 * @param plan plan path
 * @param id day-based or name id
 */
public record ResourceKey(String type, String plan, String id) {

    public ResourceKey {
        ResourceNames.checkType(type);
        ResourceNames.checkPlan(plan);
        ResourceNames.checkId(id);
    }

    public static ResourceKey of(Resource resource) {
        return new ResourceKey(resource.type(), resource.plan(), resource.id());
    }

    @Override
    public String toString() {
        return type + "/" + plan + "/" + id;
    }
}
