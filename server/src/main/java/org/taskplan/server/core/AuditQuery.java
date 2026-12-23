package org.taskplan.server.core;

import java.time.Instant;

/**
 * A filter over the audit log. Null filters match everything. Records come in revision order (oldest first).
 *
 * @param type resource type, or null
 * @param plan exact plan path, or null
 * @param id resource id, or null
 * @param actor principal, or null
 * @param since keep records at or after this server time, or null
 * @param limit page size, at least 1
 * @param continueToken the token of the previous page, or null for the first page
 */
public record AuditQuery(
        String type, String plan, String id, String actor, Instant since, int limit, String continueToken) {

    public AuditQuery {
        if (limit < 1) {
            throw new IllegalArgumentException("limit must be positive, got " + limit);
        }
    }
}
