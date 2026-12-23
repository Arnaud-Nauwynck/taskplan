// Generated from api/openapi.json by `make codegen`. Do not edit.
package org.taskplan.client.model;

import com.fasterxml.jackson.annotation.JsonInclude;

/** The watch cannot be resumed: list again. The stream ends after it. */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record WatchError(
        String event,
        ErrorObject error) {

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record ErrorObject(
            String code,
            Integer status,
            String title,
            String detail) {
    }
}
