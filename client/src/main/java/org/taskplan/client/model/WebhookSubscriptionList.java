// Generated from api/openapi.json by `make codegen`. Do not edit.
package org.taskplan.client.model;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.List;

@JsonInclude(JsonInclude.Include.NON_NULL)
public record WebhookSubscriptionList(
        List<WebhookSubscription> items,
        Long version,
        @JsonProperty("continue") String continueToken) {
}
