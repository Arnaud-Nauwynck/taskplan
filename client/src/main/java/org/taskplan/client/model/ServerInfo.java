// Generated from api/openapi.json by `make codegen`. Do not edit.
package org.taskplan.client.model;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.time.LocalDate;
import java.util.List;

@JsonInclude(JsonInclude.Include.NON_NULL)
public record ServerInfo(
        String version,
        List<String> apiVersions,
        String timezone,
        LocalDate today,
        Long revision,
        OidcClient oidc) {
}
