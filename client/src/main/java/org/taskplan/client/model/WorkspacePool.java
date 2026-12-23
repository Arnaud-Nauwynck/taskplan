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

/** A resource of type workspace-pool. */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record WorkspacePool(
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
        TemplateObject template,
        Map<String, String> hostSelector,
        Object mode,
        List<String> contextCommandAllowlist,
        ExecutorConfigObject executorConfig,
        Integer min,
        Integer max,
        Integer minIdle,
        String idleTimeout,
        String shutdownGracePeriod,
        Integer maxReuses,
        String runTimeout,
        @JsonAnySetter @JsonAnyGetter Map<String, Object> additionalProperties) {

    public WorkspacePool {
        additionalProperties = additionalProperties == null
                ? Map.of()
                : Collections.unmodifiableMap(new LinkedHashMap<>(additionalProperties));
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record TemplateObject(
            String repository,
            String baseRef,
            Object submodules,
            List<String> sparsePaths,
            List<String> setupCommands,
            List<String> cachePaths,
            String pushRemote,
            Map<String, String> labels,
            List<Object> executors,
            @JsonAnySetter @JsonAnyGetter Map<String, Object> additionalProperties) {

        public TemplateObject {
            additionalProperties = additionalProperties == null
                    ? Map.of()
                    : Collections.unmodifiableMap(new LinkedHashMap<>(additionalProperties));
        }
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record ExecutorConfigObject(
            PromptObject prompt) {

        @JsonInclude(JsonInclude.Include.NON_NULL)
        public record PromptObject(
                List<String> command,
                Object onContextFailure,
                Map<String, PricesItem> prices) {

            @JsonInclude(JsonInclude.Include.NON_NULL)
            public record PricesItem(
                    Double inputUsdPerMillion,
                    Double outputUsdPerMillion) {
            }
        }
    }
}
