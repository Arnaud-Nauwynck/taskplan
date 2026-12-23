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

/** A resource of type admission-hook. */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record AdmissionHook(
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
        Object mode,
        MatchObject match,
        String expression,
        WebhookObject webhook,
        String builtin,
        String message,
        Integer order,
        Object failurePolicy,
        @JsonAnySetter @JsonAnyGetter Map<String, Object> additionalProperties) {

    public AdmissionHook {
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
