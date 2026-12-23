package org.taskplan.cli.runner;

import java.time.Duration;
import java.util.Objects;
import org.taskplan.client.Json;
import org.taskplan.client.api.ApiException;
import org.taskplan.client.http.HttpApiClient;
import tools.jackson.databind.node.ObjectNode;

/**
 * The token handed to an executor (PRD.md, Identity): a short-lived scoped token limited to reading the tasks of the run's
 * plan, issued by {@code POST /tokens} under the runner's own credential. Only a server without that endpoint (404) makes
 * the executor get the runner's token; any other refusal is thrown, so the broader token is never handed out by accident.
 */
public final class RunTokens {

    /** The longest lifetime the server grants. */
    private static final Duration MAX_TTL = Duration.ofDays(1);

    private final HttpApiClient api;
    private final String runnerToken;

    /**
     * @param api a client authenticated as the runner
     * @param runnerToken the runner's token, or null when the server needs none
     */
    public RunTokens(HttpApiClient api, String runnerToken) {
        this.api = Objects.requireNonNull(api, "api");
        this.runnerToken = runnerToken;
    }

    /**
     * A token for one run.
     *
     * @param plan the plan of the task
     * @param ttl how long the run may take; capped at one day
     */
    public String forRun(String plan, Duration ttl) {
        ObjectNode request = Json.mapper().createObjectNode();
        request.put("expiresInSeconds", Math.clamp(ttl.toSeconds(), 1, MAX_TTL.toSeconds()));
        ObjectNode rule = request.putArray("rules").addObject();
        rule.putArray("types").add("task");
        rule.putArray("verbs").add("get").add("list");
        request.putObject("constraints").put("plan", plan);
        try {
            return api.issueToken(request);
        } catch (ApiException e) {
            if (e.status() == 404) {
                return runnerToken;
            }
            throw e;
        }
    }
}
