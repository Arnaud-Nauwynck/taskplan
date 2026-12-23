package org.taskplan.operator;

import java.util.Objects;
import org.taskplan.client.model.Resource;

/**
 * The work-queue key of a resource: its plan and id. Two events on the same resource map to the same key, so the queue
 * dedups them.
 *
 * @param plan the plan of the resource
 * @param id the id of the resource
 */
public record ResourceKey(String plan, String id) {

    public ResourceKey {
        Objects.requireNonNull(plan, "plan");
        Objects.requireNonNull(id, "id");
    }

    /** The key of {@code resource}. */
    public static ResourceKey of(Resource resource) {
        return new ResourceKey(resource.plan(), resource.id());
    }
}
