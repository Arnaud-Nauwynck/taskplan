// Generated from api/openapi.json by `make codegen`. Do not edit.
package org.taskplan.client.model;

import com.fasterxml.jackson.annotation.JsonAnyGetter;
import com.fasterxml.jackson.annotation.JsonAnySetter;
import com.fasterxml.jackson.annotation.JsonInclude;
import java.time.Instant;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** The whole new state; fields left out are removed. Plan_Body has the full rules of the body. */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record PlanReplace(
        Long version,
        Map<String, String> labels,
        Instant expireTime,
        List<String> finalizers,
        @JsonAnySetter @JsonAnyGetter Map<String, Object> additionalProperties) {

    public PlanReplace {
        additionalProperties = additionalProperties == null
                ? Map.of()
                : Collections.unmodifiableMap(new LinkedHashMap<>(additionalProperties));
    }
}
