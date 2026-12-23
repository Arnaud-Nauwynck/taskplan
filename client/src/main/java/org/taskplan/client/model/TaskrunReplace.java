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

/** The whole new state; fields left out are removed. Taskrun_Body has the full rules of the body. */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record TaskrunReplace(
        Long version,
        Map<String, String> labels,
        Instant expireTime,
        List<OwnerReference> ownerReferences,
        List<String> finalizers,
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

    public TaskrunReplace {
        additionalProperties = additionalProperties == null
                ? Map.of()
                : Collections.unmodifiableMap(new LinkedHashMap<>(additionalProperties));
    }
}
