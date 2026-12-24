package org.taskplan.client.api;

import java.time.Duration;
import java.util.List;
import org.taskplan.client.model.Resource;
import tools.jackson.databind.node.ObjectNode;

/**
 * The typed API an operator, the runner or the CLI programs against. Same verbs and semantics as REST (PRD.md, API
 * versioning): a call the server rejects throws an {@link ApiException} carrying the HTTP status, and a watch from a
 * compacted version throws a {@link GoneException} (410): the caller lists again.
 *
 * <p>The HTTP implementation is {@code org.taskplan.client.http.HttpApiClient}; the in-process one of the server has the
 * same shape.
 */
public interface ApiClient {

    /**
     * The stored resource.
     *
     * @throws ApiException with status 404 when absent
     */
    Resource get(String plan, String type, String id);

    /** One page of the resources of {@code type} visible from {@code options.plan()}, read at a list revision. */
    ListPage list(ListOptions options);

    /** Creates a resource in {@code plan}; {@code body} is the wire object without server-owned fields. */
    Resource create(String plan, String type, ObjectNode body);

    /**
     * Merge-patches a resource. With {@code expectedVersion} the patch is a compare-and-set (sent as {@code If-Match});
     * without it the server merges against the latest version.
     */
    Resource patch(String plan, String type, String id, ObjectNode patch, Long expectedVersion);

    /**
     * Deletes a resource.
     *
     * @return the last state of the resource, or null when the server sent no body
     */
    Resource delete(String plan, String type, String id, Long expectedVersion);

    /**
     * Opens a watch from {@code options.sinceVersion()}. The returned watch delivers events until it is closed; the caller
     * decides whether to resume.
     *
     * @throws GoneException when the events after that version are no longer retained: the caller lists again
     * @throws ApiException on any other refusal (for example 403 when the principal may not watch the type)
     */
    ApiWatch watch(WatchOptions options);

    /**
     * Deletes a resource, choosing what happens to the resources it owns. When finalizers remain, the returned resource
     * carries a {@code deletionTime} and goes once they are removed.
     *
     * @param propagation the propagation, or null for the server's default ({@link Propagation#BACKGROUND})
     * @return the last state of the resource, or null when the server sent no body
     * @throws UnsupportedOperationException when the implementation cannot orphan dependents
     */
    default Resource delete(String plan, String type, String id, Long expectedVersion, Propagation propagation) {
        if (propagation == Propagation.ORPHAN) {
            throw new UnsupportedOperationException("this client cannot delete with propagation=orphan");
        }
        return delete(plan, type, id, expectedVersion);
    }

    /** What a delete does with the resources owned by the deleted one. */
    enum Propagation {
        /** The garbage collector deletes them once the owner is removed. */
        BACKGROUND("background"),
        /** They stay, without the owner reference. */
        ORPHAN("orphan");

        private final String wireName;

        Propagation(String wireName) {
            this.wireName = wireName;
        }

        /** The value of the {@code propagation} query parameter. */
        public String wireName() {
            return wireName;
        }
    }

    /**
     * Uploads artifact content that is over the inline cap; the artifact then created in {@code plan} names it as its
     * {@code contentRef}.
     *
     * @return the content reference
     * @throws UnsupportedOperationException when the implementation or the server keeps no blobs
     */
    default String upload(String plan, byte[] content) {
        throw new UnsupportedOperationException("this client cannot upload artifact content");
    }

    /** The bytes of an artifact, whether inline or uploaded. */
    default byte[] content(String plan, String artifactId) {
        throw new UnsupportedOperationException("this client cannot download artifact content");
    }

    /**
     * The selection of a list, as the query parameters of the REST API.
     *
     * @param inherit true to include the resources of the ancestor plans
     * @param subtree true for the plan's own resources and those of all its sub-plans; exclusive with {@code inherit}
     * @param limit the page size, or 0 for no limit
     * @param continueToken the token of the next page, or null for the first one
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
        }

        /** A selection without the sub-plans. */
        public ListOptions(
                String plan,
                String type,
                boolean inherit,
                String labelSelector,
                String fieldSelector,
                int limit,
                String continueToken) {
            this(plan, type, inherit, false, labelSelector, fieldSelector, limit, continueToken);
        }

        /** The default selection of {@code type} in {@code plan}: inherited, unfiltered, no limit. */
        public static ListOptions of(String plan, String type) {
            return new ListOptions(plan, type, true, null, null, 0, null);
        }

        /** {@code type} in {@code plan} and all its sub-plans, with the given selectors, no limit. */
        public static ListOptions subtreeOf(String plan, String type, String labelSelector, String fieldSelector) {
            return new ListOptions(plan, type, false, true, labelSelector, fieldSelector, 0, null);
        }

        /** The same selection, continuing from {@code token}. */
        public ListOptions withContinue(String token) {
            return new ListOptions(plan, type, inherit, subtree, labelSelector, fieldSelector, limit, token);
        }
    }

    /**
     * A watch on the same selection as a list, from a version the caller has already seen.
     *
     * @param plan the plan of a per-type watch, or null for a cross-plan watch on {@code types}
     * @param types the watched types (a per-type watch has exactly one)
     * @param subtree as in {@link ListOptions}; a per-type watch only
     * @param sinceVersion the watch delivers the events with a version above this one
     */
    record WatchOptions(
            String plan,
            List<String> types,
            boolean inherit,
            boolean subtree,
            String labelSelector,
            String fieldSelector,
            long sinceVersion) {

        public WatchOptions {
            if (inherit && subtree) {
                throw new IllegalArgumentException("inherit and subtree are exclusive");
            }
        }

        /** A watch without the sub-plans. */
        public WatchOptions(
                String plan,
                List<String> types,
                boolean inherit,
                String labelSelector,
                String fieldSelector,
                long sinceVersion) {
            this(plan, types, inherit, false, labelSelector, fieldSelector, sinceVersion);
        }

        /** A per-type watch of {@code type} in {@code plan}, from {@code sinceVersion}. */
        public static WatchOptions of(String plan, String type, long sinceVersion) {
            return new WatchOptions(plan, List.of(type), true, null, null, sinceVersion);
        }
    }

    /** An open watch. {@link #next} returns the next item, {@link WatchItem.Idle} when nothing came for a while. */
    interface ApiWatch extends AutoCloseable {

        /**
         * The next item, waiting up to {@code idle} for one.
         *
         * @return a change, a bookmark, {@link WatchItem.Idle} when nothing arrived in time, or {@link WatchItem.Closed}
         *     once the stream has ended (the caller may resume from the last version it saw)
         * @throws GoneException when the server ends the stream with a 410 (compaction during the stream)
         * @throws ApiException when the server ends the stream with another error
         * @throws InterruptedException when the waiting thread is interrupted
         */
        WatchItem next(Duration idle) throws InterruptedException;

        /** Ends the watch and releases its connection. Safe to call from another thread and more than once. */
        @Override
        void close();
    }
}
