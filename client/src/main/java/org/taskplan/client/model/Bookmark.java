// Generated from api/openapi.json by `make codegen`. Do not edit.
package org.taskplan.client.model;

import com.fasterxml.jackson.annotation.JsonInclude;

/** Everything up to version was delivered: resume from it. */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record Bookmark(
        String event,
        Long version) {
}
