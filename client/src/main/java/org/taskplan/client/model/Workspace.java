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

/** A resource of type workspace. */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record Workspace(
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
        String host,
        String path,
        String repository,
        String baseRef,
        Object submodules,
        List<String> sparsePaths,
        List<Object> executors,
        Object phase,
        Object drainReason,
        UsageObject usage,
        Instant lastHeartbeatTime,
        Integer reuseCount,
        String message,
        @JsonAnySetter @JsonAnyGetter Map<String, Object> additionalProperties) {

    public Workspace {
        additionalProperties = additionalProperties == null
                ? Map.of()
                : Collections.unmodifiableMap(new LinkedHashMap<>(additionalProperties));
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record UsageObject(
            Object readWrite,
            List<String> readOnly) {
    }
}
