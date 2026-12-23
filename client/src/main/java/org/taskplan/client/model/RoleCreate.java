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

/** Input to create it. Role_Body has the full rules of the body. */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record RoleCreate(
        String id,
        Map<String, String> labels,
        Instant expireTime,
        List<OwnerReference> ownerReferences,
        List<String> finalizers,
        String description,
        List<RulesItem> rules,
        @JsonAnySetter @JsonAnyGetter Map<String, Object> additionalProperties) {

    public RoleCreate {
        additionalProperties = additionalProperties == null
                ? Map.of()
                : Collections.unmodifiableMap(new LinkedHashMap<>(additionalProperties));
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record RulesItem(
            List<String> types,
            List<Object> verbs) {
    }
}
