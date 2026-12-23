package org.taskplan.server.core;

import java.util.List;

/**
 * One page of a list.
 *
 * @param items the resources, ordered by (plan, id)
 * @param revision the store revision the page was read at
 * @param continueToken token for the next page, or null when this is the last page
 */
public record ListResult(List<Resource> items, long revision, String continueToken) {

    public ListResult {
        items = List.copyOf(items);
    }
}
