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

/** A plan: a container of resources. Its id is its dotted path. */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record Plan(
        String type,
        String plan,
        String id,
        Long version,
        Instant createdTime,
        Instant updatedTime,
        String createdBy,
        String updatedBy,
        Map<String, String> labels,
        Instant expireTime,
        List<OwnerReference> ownerReferences,
        List<String> finalizers,
        Instant deletionTime,
        @JsonAnySetter @JsonAnyGetter Map<String, Object> additionalProperties) {

    public Plan {
        additionalProperties = additionalProperties == null
                ? Map.of()
                : Collections.unmodifiableMap(new LinkedHashMap<>(additionalProperties));
    }
}
