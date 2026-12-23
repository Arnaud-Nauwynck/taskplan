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

/** The whole new state; fields left out are removed. AdmissionHook_Body has the full rules of the body. */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record AdmissionHookReplace(
        Long version,
        Map<String, String> labels,
        Instant expireTime,
        List<OwnerReference> ownerReferences,
        List<String> finalizers,
        Object mode,
        MatchObject match,
        String expression,
        WebhookObject webhook,
        String builtin,
        String message,
        Integer order,
        Object failurePolicy,
        @JsonAnySetter @JsonAnyGetter Map<String, Object> additionalProperties) {

    public AdmissionHookReplace {
        additionalProperties = additionalProperties == null
                ? Map.of()
                : Collections.unmodifiableMap(new LinkedHashMap<>(additionalProperties));
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record MatchObject(
            List<String> types,
            List<Object> verbs,
            String labelSelector) {
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record WebhookObject(
            String url,
            String caBundle,
            String timeout) {
    }
}
