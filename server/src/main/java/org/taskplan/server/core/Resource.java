package org.taskplan.server.core;

import java.time.Instant;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import tools.jackson.databind.node.ObjectNode;

/**
 * An immutable resource: a flat JSON document made of a system envelope (set by the server) and an opaque body
 * (every other top-level field). The core does not interpret the body; it only validates it against the type's
 * optional schema (PRD.md, Resource model).
 *
 * <p>{@code expireTime} is optional: an expired resource is treated as absent by reads and lists until the reaper
 * deletes it (PRD-technical.md, Leases and expiry). Only server time counts.
 *
 * @param type resource type, e.g. {@code task}
 * @param plan plan path the resource lives in
 * @param id day-based or name id
 * @param version global revision of the last write
 * @param createdTime UTC time of creation
 * @param updatedTime UTC time of the last write
 * @param createdBy principal that created the resource
 * @param updatedBy principal that last wrote the resource
 * @param labels client-settable labels; never null
 * @param expireTime optional expiry in server time, or null
 * @param body every top-level field that is not a system field; the node is copied on construction and on access
 */
public record Resource(
        String type,
        String plan,
        String id,
        long version,
        Instant createdTime,
        Instant updatedTime,
        String createdBy,
        String updatedBy,
        Map<String, String> labels,
        Instant expireTime,
        ObjectNode body) {

    /** Field names owned by the server. Clients may not send them in a body. {@code labels} and {@code expireTime} are client-settable. */
    public static final Set<String> SERVER_FIELDS =
            Set.of("type", "plan", "id", "version", "createdTime", "updatedTime", "createdBy", "updatedBy");

    /** All system field names, including the client-settable ones. */
    public static final Set<String> SYSTEM_FIELDS = Set.of(
            "type",
            "plan",
            "id",
            "version",
            "createdTime",
            "updatedTime",
            "createdBy",
            "updatedBy",
            "labels",
            "expireTime");

    public Resource {
        ResourceNames.checkType(type);
        ResourceNames.checkPlan(plan);
        ResourceNames.checkId(id);
        if (version < 0) {
            throw new ResourceValidationException("version must be non-negative, got " + version);
        }
        Objects.requireNonNull(createdTime, "createdTime");
        Objects.requireNonNull(updatedTime, "updatedTime");
        requireNonBlank(createdBy, "createdBy");
        requireNonBlank(updatedBy, "updatedBy");
        labels = ResourceNames.checkLabels(labels);
        Objects.requireNonNull(body, "body");
        for (String name : body.propertyNames()) {
            if (SYSTEM_FIELDS.contains(name)) {
                throw new ResourceValidationException("body must not contain system field '" + name + "'");
            }
        }
        body = body.deepCopy();
    }

    /** A copy of this resource with {@code version} replaced (used by stores when they assign revisions). */
    public Resource withVersion(long newVersion) {
        return new Resource(
                type, plan, id, newVersion, createdTime, updatedTime, createdBy, updatedBy, labels, expireTime, body);
    }

    @Override
    public ObjectNode body() {
        return body.deepCopy();
    }

    /** True when the resource has an {@code expireTime} at or before {@code now}. */
    public boolean isExpired(Instant now) {
        return expireTime != null && !now.isBefore(expireTime);
    }

    private static void requireNonBlank(String value, String field) {
        if (value == null || value.isBlank()) {
            throw new ResourceValidationException(field + " must not be blank");
        }
    }
}
