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

/** A resource of type taskrun. */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record Taskrun(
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
        String task,
        String workspace,
        Object executor,
        String command,
        Object access,
        Object phase,
        String agent,
        Instant startTime,
        Instant endTime,
        Integer exitCode,
        Object reason,
        String outputRef,
        String model,
        Integer inputTokens,
        Integer outputTokens,
        Double costUsd,
        Integer durationMs,
        String traceId,
        @JsonAnySetter @JsonAnyGetter Map<String, Object> additionalProperties) {

    public Taskrun {
        additionalProperties = additionalProperties == null
                ? Map.of()
                : Collections.unmodifiableMap(new LinkedHashMap<>(additionalProperties));
    }
}
