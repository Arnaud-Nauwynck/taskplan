package org.taskplan.client.api;

import java.util.List;
import org.taskplan.client.model.Resource;

/**
 * One page of a list.
 *
 * @param items the resources of the page
 * @param version the list revision the page was read at: an informer watches from it
 * @param continueToken the token of the next page, or null when this page is the last
 */
public record ListPage(List<Resource> items, long version, String continueToken) {

    public ListPage {
        items = List.copyOf(items);
    }
}
