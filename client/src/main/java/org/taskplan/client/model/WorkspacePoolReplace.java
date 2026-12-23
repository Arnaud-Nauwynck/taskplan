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

/** The whole new state; fields left out are removed. WorkspacePool_Body has the full rules of the body. */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record WorkspacePoolReplace(
        Long version,
        Map<String, String> labels,
        Instant expireTime,
        List<OwnerReference> ownerReferences,
        List<String> finalizers,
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

    public WorkspacePoolReplace {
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
