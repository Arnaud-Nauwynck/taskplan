package org.taskplan.server.core;

import java.util.List;

/**
 * One page of the audit log.
 *
 * @param items the matching records, in revision order
 * @param continueToken token for the next page, or null when this is the last page
 */
public record AuditPage(List<AuditRecord> items, String continueToken) {

    public AuditPage {
        items = List.copyOf(items);
    }
}
