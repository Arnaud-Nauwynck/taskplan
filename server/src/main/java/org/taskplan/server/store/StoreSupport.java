package org.taskplan.server.store;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;
import java.util.Optional;
import org.taskplan.server.core.ApiExceptions.AlreadyExistsException;
import org.taskplan.server.core.ApiExceptions.InvalidException;
import org.taskplan.server.core.ApiExceptions.NotFoundException;
import org.taskplan.server.core.ApiExceptions.VersionConflictException;
import org.taskplan.server.core.AuditPage;
import org.taskplan.server.core.AuditQuery;
import org.taskplan.server.core.AuditRecord;
import org.taskplan.server.core.ErrorCode;
import org.taskplan.server.core.Event;
import org.taskplan.server.core.Event.EventType;
import org.taskplan.server.core.JsonDiff;
import org.taskplan.server.core.ListQuery;
import org.taskplan.server.core.ListResult;
import org.taskplan.server.core.Mutation;
import org.taskplan.server.core.PlanPath;
import org.taskplan.server.core.Resource;
import org.taskplan.server.core.ResourceCodec;
import org.taskplan.server.core.ResourceKey;
import org.taskplan.server.core.Selectors;
import org.taskplan.server.core.Selectors.SortKey;
import org.taskplan.server.core.WriteContext;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * Logic shared by the storage backends: storage order, expiry, list paging and the validation of an atomic batch.
 * Backends differ only in how they persist the state; these rules are the ones the SPI contract states.
 */
public final class StoreSupport {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    /** Storage order: type, then plan, then id. Lists within one type are therefore ordered by (plan, id). */
    public static final Comparator<ResourceKey> ORDER = Comparator.comparing(ResourceKey::type)
            .thenComparing(ResourceKey::plan)
            .thenComparing(ResourceKey::id);

    private StoreSupport() {}

    /**
     * The effect of a validated batch, not yet applied.
     *
     * @param events one event per mutation, in batch order
     * @param changes the final state per key touched by the batch; null means deleted
     * @param results the stored resources of the create and update mutations, in batch order
     * @param audit one audit record per event, in event order
     * @param revision the revision after the batch
     */
    public record Plan(
            List<Event> events,
            Map<ResourceKey, Resource> changes,
            List<Resource> results,
            List<AuditRecord> audit,
            long revision) {}

    /** The stored resource under {@code key} if it is live (present and not expired) at {@code now}, else null. */
    public static Resource live(Map<ResourceKey, Resource> objects, ResourceKey key, Instant now) {
        Resource resource = objects.get(key);
        return resource == null || resource.isExpired(now) ? null : resource;
    }

    /**
     * Validates the batch against the state, seeing the batch's own earlier writes, and returns its effect. Nothing is
     * applied; a failing mutation fails the whole batch.
     *
     * @throws AlreadyExistsException create on a live key
     * @throws NotFoundException update or delete of an absent key
     * @throws VersionConflictException expected version mismatch
     */
    public static Plan plan(Map<ResourceKey, Resource> objects, List<Mutation> mutations, long revision, Instant now) {
        Map<ResourceKey, Resource> changes = new HashMap<>();
        List<Event> events = new ArrayList<>();
        List<Resource> results = new ArrayList<>();
        List<AuditRecord> audit = new ArrayList<>();
        WriteContext context = WriteContext.CURRENT.isBound() ? WriteContext.CURRENT.get() : null;
        long next = revision;
        for (Mutation mutation : mutations) {
            next++;
            switch (mutation) {
                case Mutation.Create create -> {
                    ResourceKey key = ResourceKey.of(create.resource());
                    if (current(objects, changes, key, now) != null) {
                        throw new AlreadyExistsException("resource already exists: " + key, key.toString());
                    }
                    // An expired resource still stored under the key is replaced: its removal is an event of its own,
                    // so informers that hold it see DELETED before the new ADDED.
                    Resource lingering = changes.containsKey(key) ? changes.get(key) : objects.get(key);
                    if (lingering != null) {
                        events.add(new Event(EventType.DELETED, key, next, lingering));
                        audit.add(
                                auditOf(context, false, AuditRecord.DELETE, next, now, lingering, removal(lingering)));
                        next++;
                    }
                    Resource stored = create.resource().withVersion(next);
                    changes.put(key, stored);
                    events.add(new Event(EventType.ADDED, key, next, stored));
                    audit.add(auditOf(context, true, AuditRecord.CREATE, next, now, stored, creation(stored)));
                    results.add(stored);
                }
                case Mutation.Update update -> {
                    ResourceKey key = ResourceKey.of(update.resource());
                    Resource before = requireCurrent(objects, changes, key, now);
                    checkVersion(before, update.expectedVersion(), key);
                    Resource stored = update.resource().withVersion(next);
                    changes.put(key, stored);
                    events.add(new Event(EventType.MODIFIED, key, next, stored, before.labels()));
                    audit.add(auditOf(context, true, AuditRecord.REPLACE, next, now, stored, change(before, stored)));
                    results.add(stored);
                }
                case Mutation.Delete delete -> {
                    ResourceKey key = delete.key();
                    Resource before = requireCurrent(objects, changes, key, now);
                    checkVersion(before, delete.expectedVersion(), key);
                    changes.put(key, null);
                    events.add(new Event(EventType.DELETED, key, next, before));
                    audit.add(auditOf(context, true, AuditRecord.DELETE, next, now, before, removal(before)));
                }
                case Mutation.Expire expire -> {
                    ResourceKey key = expire.key();
                    Resource stored = changes.containsKey(key) ? changes.get(key) : objects.get(key);
                    if (stored == null) {
                        throw new NotFoundException("no such resource: " + key, key.toString());
                    }
                    if (!stored.isExpired(now)) {
                        throw new VersionConflictException("resource " + key + " has not expired", key.toString());
                    }
                    checkVersion(stored, expire.expectedVersion(), key);
                    changes.put(key, null);
                    events.add(new Event(EventType.DELETED, key, next, stored));
                    audit.add(auditOf(context, false, AuditRecord.DELETE, next, now, stored, removal(stored)));
                }
            }
        }
        return new Plan(events, changes, results, audit, next);
    }

    /**
     * The audit record of one write. The actor and request id come from the request's {@link WriteContext} when it has them,
     * else the actor is the resource's last writer. The verb is the context's verb when {@code verbFromContext} (the write the
     * request asked for), else {@code defaultVerb} (a write the store makes on the side, such as the removal of an expired
     * resource a create replaces).
     */
    private static AuditRecord auditOf(
            WriteContext context,
            boolean verbFromContext,
            String defaultVerb,
            long revision,
            Instant now,
            Resource resource,
            JsonNode patch) {
        String verb = verbFromContext && context != null && context.verb() != null ? context.verb() : defaultVerb;
        String actor = context == null || context.actor() == null ? resource.updatedBy() : context.actor();
        String requestId = context == null ? null : context.requestId();
        String impersonatedBy = context == null ? null : context.impersonatedBy();
        return new AuditRecord(
                revision,
                now,
                actor,
                verb,
                resource.type(),
                resource.plan(),
                resource.id(),
                patch,
                requestId,
                impersonatedBy);
    }

    private static JsonNode documentOf(Resource resource) {
        return JSON.readTree(ResourceCodec.toJson(resource));
    }

    /** Patch of a create: one {@code add} at the root carrying the new document. */
    private static JsonNode creation(Resource stored) {
        ArrayNode patch = JSON.createArrayNode();
        patch.addObject().put("op", "add").put("path", "").set("value", documentOf(stored));
        return patch;
    }

    /** Patch of a delete: one {@code remove} at the root carrying the removed document in {@code value}. */
    private static JsonNode removal(Resource removed) {
        ArrayNode patch = JSON.createArrayNode();
        patch.addObject().put("op", "remove").put("path", "").set("value", documentOf(removed));
        return patch;
    }

    /** Patch of an update: the RFC 6902 diff from the old document to the new one. */
    private static JsonNode change(Resource before, Resource after) {
        return JsonDiff.diff(documentOf(before), documentOf(after));
    }

    /**
     * One page of resources matching {@code query}, in the query's sort order (default: {@code createdTime}, then plan and
     * id). A continue token names the last item returned; the next page starts after it in the same order. The token
     * carries a hash of the query, so it is refused for any other query.
     *
     * @param objects every stored resource, in {@link #ORDER}
     * @throws InvalidException {@code invalid} (400) for a malformed or foreign continue token
     */
    public static ListResult page(
            NavigableMap<ResourceKey, Resource> objects, ListQuery query, Instant now, long revision) {
        return page(objects, query, now, revision, objects.keySet());
    }

    /**
     * Same as {@link #page(NavigableMap, ListQuery, Instant, long)}, but only the {@code candidates} are examined. An index
     * passes a superset of the matches, and the filter here decides every match, so the result is the same as a full scan.
     */
    public static ListResult page(
            Map<ResourceKey, Resource> objects,
            ListQuery query,
            Instant now,
            long revision,
            Collection<ResourceKey> candidates) {
        List<SortKey> sort = sortOf(query);
        List<Row> rows = new ArrayList<>();
        for (ResourceKey key : candidates) {
            if (!key.type().equals(query.type())) {
                continue;
            }
            Resource resource = objects.get(key);
            if (resource == null) {
                continue;
            }
            if (resource.isExpired(now) || !planMatches(query, key.plan())) {
                continue;
            }
            if (!query.labelSelector().matches(resource.labels())
                    || !query.fieldSelector().matches(resource)
                    || !query.textSearch().matches(resource)) {
                continue;
            }
            List<JsonNode> values = new ArrayList<>(sort.size());
            for (SortKey sortKey : sort) {
                values.add(Selectors.sortValue(resource, sortKey.path()));
            }
            rows.add(new Row(key, resource, values));
        }
        rows.sort((a, b) -> compareRows(a, b, sort));

        Cursor cursor = decodeCursor(query, sort);
        int start = 0;
        if (cursor != null) {
            while (start < rows.size() && compareRows(rows.get(start), cursor, sort) <= 0) {
                start++;
            }
        }
        List<Resource> items = new ArrayList<>();
        String next = null;
        for (int i = start; i < rows.size(); i++) {
            if (query.limit() > 0 && items.size() == query.limit()) {
                next = encodeCursor(query, rows.get(i - 1));
                break;
            }
            items.add(rows.get(i).resource());
        }
        return new ListResult(items, revision, next);
    }

    /** One resource of a list with its sort values. */
    private record Row(ResourceKey key, Resource resource, List<JsonNode> values) {}

    /**
     * A position in the sort order: the sort values and key of the last item of the previous page. A value is null when that
     * item had none.
     */
    public record Cursor(List<JsonNode> values, ResourceKey key) {}

    /**
     * Where the page of {@code query} starts, from its continue token; empty for the first page. For a backend that pages in
     * its database.
     *
     * @throws InvalidException {@code invalid} (400) for a malformed or foreign continue token
     */
    public static Optional<Cursor> cursor(ListQuery query) {
        return Optional.ofNullable(decodeCursor(query, sortOf(query)));
    }

    /** The continue token of a page of {@code query} that ends with {@code last}. */
    public static String continueTokenAfter(ListQuery query, Resource last) {
        List<JsonNode> values = sortOf(query).stream()
                .map(key -> Selectors.sortValue(last, key.path()))
                .toList();
        return encodeCursor(query, new Row(ResourceKey.of(last), last, values));
    }

    private static List<SortKey> sortOf(ListQuery query) {
        return query.sort().isEmpty() ? ListQuery.DEFAULT_SORT : query.sort();
    }

    private static int compareRows(Row a, Row b, List<SortKey> sort) {
        return compareTuples(a.values(), a.key(), b.values(), b.key(), sort);
    }

    private static int compareRows(Row a, Cursor b, List<SortKey> sort) {
        return compareTuples(a.values(), a.key(), b.values(), b.key(), sort);
    }

    private static int compareTuples(
            List<JsonNode> av, ResourceKey ak, List<JsonNode> bv, ResourceKey bk, List<SortKey> sort) {
        for (int i = 0; i < sort.size(); i++) {
            int c = Selectors.compareValues(av.get(i), bv.get(i));
            if (c != 0) {
                return sort.get(i).descending() ? -c : c;
            }
        }
        return ORDER.compare(ak, bk);
    }

    private static boolean planMatches(ListQuery query, String candidate) {
        if (query.plans().isEmpty()) {
            return true;
        }
        for (String plan : query.plans()) {
            if (query.includeSubPlans() ? PlanPath.isWithin(candidate, plan) : candidate.equals(plan)) {
                return true;
            }
        }
        return false;
    }

    private static String encodeCursor(ListQuery query, Row last) {
        ObjectNode node = JSON.createObjectNode();
        node.put("f", fingerprintOf(query));
        ArrayNode values = node.putArray("v");
        for (JsonNode value : last.values()) {
            if (value == null) {
                values.addNull();
            } else {
                values.add(value);
            }
        }
        node.put("p", last.key().plan());
        node.put("i", last.key().id());
        return Base64.getUrlEncoder()
                .withoutPadding()
                .encodeToString(JSON.writeValueAsString(node).getBytes(StandardCharsets.UTF_8));
    }

    private static Cursor decodeCursor(ListQuery query, List<SortKey> sort) {
        if (query.continueToken() == null) {
            return null;
        }
        JsonNode node;
        try {
            String raw = new String(Base64.getUrlDecoder().decode(query.continueToken()), StandardCharsets.UTF_8);
            node = JSON.readTree(raw);
        } catch (IllegalArgumentException | JacksonException e) {
            throw invalidToken("invalid continue token");
        }
        JsonNode fingerprint = node == null ? null : node.get("f");
        JsonNode values = node == null ? null : node.get("v");
        JsonNode plan = node == null ? null : node.get("p");
        JsonNode id = node == null ? null : node.get("i");
        if (fingerprint == null || values == null || !values.isArray() || plan == null || id == null) {
            throw invalidToken("invalid continue token");
        }
        if (!fingerprint.isString() || !fingerprint.stringValue().equals(fingerprintOf(query))) {
            throw invalidToken("continue token belongs to another query");
        }
        if (values.size() != sort.size()) {
            throw invalidToken("continue token does not match the sort order");
        }
        List<JsonNode> sortValues = new ArrayList<>();
        for (JsonNode value : values) {
            sortValues.add(value.isNull() ? null : value);
        }
        return new Cursor(sortValues, new ResourceKey(query.type(), plan.stringValue(), id.stringValue()));
    }

    private static String fingerprintOf(ListQuery query) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(query.fingerprint().getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest, 0, 16);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is not available", e);
        }
    }

    private static InvalidException invalidToken(String detail) {
        return new InvalidException(ErrorCode.INVALID, detail, List.of());
    }

    /**
     * One page of the audit records matching {@code query}. {@code log} holds every record in revision order. The continue
     * token names the revision of the last record returned; the next page starts after it.
     *
     * @throws InvalidException {@code invalid} (400) for a malformed continue token
     */
    public static AuditPage audit(List<AuditRecord> log, AuditQuery query) {
        long after = auditAfter(query);
        List<AuditRecord> items = new ArrayList<>();
        for (AuditRecord record : log) {
            if (record.revision() <= after || !auditMatches(query, record)) {
                continue;
            }
            if (items.size() == query.limit()) {
                String last = items.getLast().revision() + "";
                return new AuditPage(
                        items,
                        Base64.getUrlEncoder().withoutPadding().encodeToString(last.getBytes(StandardCharsets.UTF_8)));
            }
            items.add(record);
        }
        return new AuditPage(items, null);
    }

    /**
     * The revision after which the page of {@code query} starts: 0 for the first page, else what its continue token names.
     *
     * @throws InvalidException {@code invalid} (400) for a malformed continue token
     */
    public static long auditAfter(AuditQuery query) {
        if (query.continueToken() == null) {
            return 0;
        }
        try {
            String raw = new String(Base64.getUrlDecoder().decode(query.continueToken()), StandardCharsets.UTF_8);
            return Long.parseLong(raw);
        } catch (IllegalArgumentException e) {
            throw invalidToken("invalid continue token");
        }
    }

    private static boolean auditMatches(AuditQuery query, AuditRecord record) {
        return (query.type() == null || query.type().equals(record.type()))
                && (query.plan() == null || query.plan().equals(record.plan()))
                && (query.id() == null || query.id().equals(record.id()))
                && (query.actor() == null || query.actor().equals(record.actor()))
                && (query.since() == null || !record.time().isBefore(query.since()));
    }

    /** The stored resource under {@code key} if its {@code expireTime} has passed at {@code now}, else null. */
    public static Resource expiredAt(Map<ResourceKey, Resource> objects, ResourceKey key, Instant now) {
        Resource resource = objects.get(key);
        return resource != null && resource.isExpired(now) ? resource : null;
    }

    /**
     * The resources of {@code objects} whose {@code expireTime} has passed at {@code now}: what the reaper removes.
     */
    public static List<Resource> expired(Map<ResourceKey, Resource> objects, Instant now) {
        List<Resource> out = new ArrayList<>();
        for (Resource resource : objects.values()) {
            if (resource.isExpired(now)) {
                out.add(resource);
            }
        }
        return out;
    }

    /** Like {@link #live} but sees the batch's staged state first. */
    private static Resource current(
            Map<ResourceKey, Resource> objects, Map<ResourceKey, Resource> changes, ResourceKey key, Instant now) {
        if (changes.containsKey(key)) {
            Resource staged = changes.get(key);
            return staged == null || staged.isExpired(now) ? null : staged;
        }
        return live(objects, key, now);
    }

    private static Resource requireCurrent(
            Map<ResourceKey, Resource> objects, Map<ResourceKey, Resource> changes, ResourceKey key, Instant now) {
        Resource resource = current(objects, changes, key, now);
        if (resource == null) {
            throw new NotFoundException("no such resource: " + key, key.toString());
        }
        return resource;
    }

    private static void checkVersion(Resource current, Long expected, ResourceKey key) {
        if (expected != null && expected != current.version()) {
            throw new VersionConflictException(
                    "version " + expected + " is stale, current version is " + current.version(), key.toString());
        }
    }
}
