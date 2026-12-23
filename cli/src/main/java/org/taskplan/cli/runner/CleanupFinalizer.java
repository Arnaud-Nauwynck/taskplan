package org.taskplan.cli.runner;

import org.taskplan.client.Json;
import org.taskplan.client.api.ApiClient;
import org.taskplan.client.api.ApiException;
import org.taskplan.client.model.Resource;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * The finalizer the runner puts on its workspaces and on its running taskruns (PRD.md, Garbage collection, Busy
 * workspace): a delete only marks the object with a {@code deletionTime}, and the object goes once the runner has stopped
 * the executor, cleaned the working directory and removed the finalizer. A change of {@code finalizers} needs the version
 * that was read, so every write here is a compare-and-set.
 */
final class CleanupFinalizer {

    static final String NAME = "runner.taskplan/cleanup";

    private CleanupFinalizer() {}

    static boolean isOn(Resource resource) {
        return resource.finalizers() != null && resource.finalizers().contains(NAME);
    }

    /** The {@code finalizers} of the resource without ours. */
    static ArrayNode without(Resource resource) {
        ArrayNode names = Json.mapper().createArrayNode();
        resource.finalizers().stream().filter(name -> !NAME.equals(name)).forEach(names::add);
        return names;
    }

    /**
     * Adds the finalizer, unless it is there or the resource is being deleted (nothing can be added then).
     *
     * @return the resource as it is now, or as it was read when it changed in the meantime
     */
    static Resource add(ApiClient api, Resource resource) {
        if (isOn(resource) || resource.deletionTime() != null) {
            return resource;
        }
        ObjectNode patch = Json.mapper().createObjectNode();
        ArrayNode names = patch.putArray("finalizers");
        if (resource.finalizers() != null) {
            resource.finalizers().forEach(names::add);
        }
        names.add(NAME);
        try {
            return api.patch(resource.plan(), resource.type(), resource.id(), patch, resource.version());
        } catch (ApiException e) {
            if (e.status() == 409) {
                return resource;
            }
            throw e;
        }
    }

    /** Removes the finalizer; does nothing when it, or the resource, is gone. A deleting resource may go with it. */
    static void remove(ApiClient api, String plan, String type, String id) {
        for (int attempt = 1; ; attempt++) {
            try {
                Resource current = api.get(plan, type, id);
                if (!isOn(current)) {
                    return;
                }
                ObjectNode patch = Json.mapper().createObjectNode();
                patch.set("finalizers", without(current));
                api.patch(current.plan(), type, id, patch, current.version());
                return;
            } catch (ApiException e) {
                if (e.status() == 404) {
                    return;
                }
                if (e.status() != 409 || attempt >= WorkspaceUsage.MAX_ATTEMPTS) {
                    throw e;
                }
            }
        }
    }
}
