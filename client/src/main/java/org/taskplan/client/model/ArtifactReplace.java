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

/** The whole new state; fields left out are removed. Artifact_Body has the full rules of the body. */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record ArtifactReplace(
        Long version,
        Map<String, String> labels,
        Instant expireTime,
        List<OwnerReference> ownerReferences,
        List<String> finalizers,
        String taskrun,
        String task,
        Object kind,
        String contentType,
        Object contentEncoding,
        String content,
        String contentRef,
        Integer chunk,
        Integer size,
        String sha256,
        @JsonAnySetter @JsonAnyGetter Map<String, Object> additionalProperties) {

    public ArtifactReplace {
        additionalProperties = additionalProperties == null
                ? Map.of()
                : Collections.unmodifiableMap(new LinkedHashMap<>(additionalProperties));
    }
}
