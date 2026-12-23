// Generated from api/openapi.json by `make codegen`. Do not edit.
package org.taskplan.client.model;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.util.List;

/** An error (RFC 9457). Some codes add members of their own. */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record Problem(
        String type,
        String title,
        Integer status,
        String detail,
        String instance,
        String code,
        List<ErrorsItem> errors,
        String resourceKey) {

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record ErrorsItem(
            String pointer,
            String message) {
    }
}
