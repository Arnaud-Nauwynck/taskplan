package org.taskplan.server.operators.client;

import java.time.Duration;
import org.taskplan.server.core.ListResult;
import org.taskplan.server.core.Resource;
import org.taskplan.server.core.ResourceKey;
import org.taskplan.server.watch.WatchItem;
import tools.jackson.databind.node.ObjectNode;

/**
 * The API an operator programs against. Same semantics and admission as REST: a call that REST rejects with an
 * {@code ApiException} (404, 409, 403, 422) throws the same exception here, and a watch from a compacted version throws
 * {@code GoneException} (410). An implementation runs as one principal, so RBAC applies to every call.
 */
public interface ApiClient {

    /**
     * The stored resource.
     *
     * @throws org.taskplan.server.core.ApiExceptions.NotFoundException when absent or not visible from its plan
     */
    Resource get(ResourceKey key);

    /** One page of the objects visible from {@code options.plan()}, with the list revision. */
    ListResult list(ListOptions options);

    /** Creates a resource in {@code plan}; {@code body} is the wire object, without server-owned fields. */
    Resource create(String plan, String type, ObjectNode body);

    /**
     * Merge-patches a resource. With {@code expectedVersion} the patch is a compare-and-set; without it the server merges
     * against the latest version.
     */
    Resource patch(ResourceKey key, ObjectNode patch, Long expectedVersion);

    /** Deletes a resource and returns its last state. */
    Resource delete(ResourceKey key, Long expectedVersion);

    /**
     * Opens a watch from {@code options.sinceVersion()}.
     *
     * @throws org.taskplan.server.core.ApiExceptions.GoneException when the events after that version are no longer
     *     retained: the caller lists again
     */
    ApiWatch watch(WatchOptions options);

    /**
     * The selection of a list, as the query parameters of the REST API.
     *
     * @param inherit true for the plan's own objects and its ancestors' (the REST default)
     * @param subtree true for the plan's own objects and those of all its sub-plans; exclusive with {@code inherit}
     * @param plan the plan, or {@code null} for every plan of the server (see {@link #everyPlan}); {@code inherit} must then be
     *     false
     */
    record ListOptions(
            String plan,
            String type,
            boolean inherit,
            boolean subtree,
            String labelSelector,
            String fieldSelector,
            int limit,
            String continueToken) {

        public ListOptions {
            if (inherit && subtree) {
                throw new IllegalArgumentException("inherit and subtree are exclusive");
            }
            if (plan == null && inherit) {
                throw new IllegalArgumentException("every plan has no ancestors to inherit from");
            }
        }

        /**
         * The objects of {@code type} in every plan of the server: each top-level plan is an isolated tree, so a list or watch
         * of one plan (even with {@code subtree}) never sees the others.
         */
        public static ListOptions everyPlan(String type, int limit, String continueToken) {
            return new ListOptions(null, type, false, true, null, null, limit, continueToken);
        }

        /** The same selection, continuing from {@code token}. */
        public ListOptions withContinue(String token) {
            return new ListOptions(plan, type, inherit, subtree, labelSelector, fieldSelector, limit, token);
        }
    }

    /**
     * A watch on the same selection as a list, from a version the caller has already seen. {@code subtree} as in
     * {@link ListOptions}.
     */
    record WatchOptions(
            String plan,
            String type,
            boolean inherit,
            boolean subtree,
            String labelSelector,
            String fieldSelector,
            long sinceVersion) {

        public WatchOptions {
            if (inherit && subtree) {
                throw new IllegalArgumentException("inherit and subtree are exclusive");
            }
            if (plan == null && inherit) {
                throw new IllegalArgumentException("every plan has no ancestors to inherit from");
            }
        }
    }

    /** An open watch. {@link #next} returns a change, a bookmark when idle, or {@link WatchItem.Closed} at the end. */
    interface ApiWatch extends AutoCloseable {

        /**
         * The next item, waiting up to {@code idle} for one.
         *
         * @throws InterruptedException when the waiting thread is interrupted
         */
        WatchItem next(Duration idle) throws InterruptedException;

        @Override
        void close();
    }
}
