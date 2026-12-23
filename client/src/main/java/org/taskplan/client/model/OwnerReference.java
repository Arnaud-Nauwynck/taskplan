// Generated from api/openapi.json by `make codegen`. Do not edit.
package org.taskplan.client.model;

import com.fasterxml.jackson.annotation.JsonInclude;

/** An owner of a resource. */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record OwnerReference(
        String type,
        String id) {
}
