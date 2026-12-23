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

/** The whole new state; fields left out are removed. WebhookSubscription_Body has the full rules of the body. */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record WebhookSubscriptionReplace(
        Long version,
        Map<String, String> labels,
        Instant expireTime,
        List<OwnerReference> ownerReferences,
        List<String> finalizers,
        String url,
        String secret,
        List<String> types,
        String plan,
        List<Object> events,
        String labelSelector,
        Boolean active,
        @JsonAnySetter @JsonAnyGetter Map<String, Object> additionalProperties) {

    public WebhookSubscriptionReplace {
        additionalProperties = additionalProperties == null
                ? Map.of()
                : Collections.unmodifiableMap(new LinkedHashMap<>(additionalProperties));
    }
}
