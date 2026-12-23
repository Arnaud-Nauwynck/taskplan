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

/** Input to create it. Lease_Body has the full rules of the body. */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record LeaseCreate(
        String id,
        Map<String, String> labels,
        Instant expireTime,
        List<OwnerReference> ownerReferences,
        List<String> finalizers,
        Object resourceType,
        String holder,
        String agent,
        String ttl,
        String workspace,
        String acquiredTime,
        String renewTime,
        @JsonAnySetter @JsonAnyGetter Map<String, Object> additionalProperties) {

    public LeaseCreate {
        additionalProperties = additionalProperties == null
                ? Map.of()
                : Collections.unmodifiableMap(new LinkedHashMap<>(additionalProperties));
    }
}
