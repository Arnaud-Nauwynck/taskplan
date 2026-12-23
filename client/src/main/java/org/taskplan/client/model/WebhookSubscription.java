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

/** A resource of type webhook-subscription. */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record WebhookSubscription(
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
        String url,
        String secret,
        List<String> types,
        List<Object> events,
        String labelSelector,
        Boolean active,
        @JsonAnySetter @JsonAnyGetter Map<String, Object> additionalProperties) {

    public WebhookSubscription {
        additionalProperties = additionalProperties == null
                ? Map.of()
                : Collections.unmodifiableMap(new LinkedHashMap<>(additionalProperties));
    }
}
