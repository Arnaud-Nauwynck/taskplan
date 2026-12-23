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

/** A resource of type task. */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record Task(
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
        String title,
        String spec,
        Object status,
        String preprompt,
        List<String> contextCommands,
        String shellCommand,
        String outputSummary,
        List<String> outputFiles,
        List<OutputRefsItem> outputRefs,
        Object closeReason,
        String kind,
        Integer priority,
        Object size,
        String estimatedDuration,
        Integer estimatedDifficulty,
        Integer maxAttempts,
        String notBefore,
        String timeout,
        Map<String, String> workspaceSelector,
        List<String> paths,
        String workspace,
        String parent,
        List<String> blockedBy,
        List<String> relatedTo,
        String duplicateOf,
        String discoveredFrom,
        @JsonAnySetter @JsonAnyGetter Map<String, Object> additionalProperties) {

    public Task {
        additionalProperties = additionalProperties == null
                ? Map.of()
                : Collections.unmodifiableMap(new LinkedHashMap<>(additionalProperties));
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record OutputRefsItem(
            Object kind,
            String ref) {
    }
}
