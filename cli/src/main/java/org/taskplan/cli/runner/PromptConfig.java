package org.taskplan.cli.runner;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.taskplan.client.Json;
import tools.jackson.databind.JsonNode;

/**
 * A pool's {@code executorConfig.prompt}.
 *
 * @param command the agent CLI and its flags; the prompt is written to its standard input
 * @param continueOnContextFailure {@code onContextFailure: continue}: run the agent although a context command failed or
 *     was refused
 * @param prices the price table by model, used when the agent reports no cost
 */
public record PromptConfig(List<String> command, boolean continueOnContextFailure, Map<String, Price> prices) {

    public static final List<String> DEFAULT_COMMAND = List.of("claude", "-p", "--output-format", "json");

    /** US dollars per million tokens. */
    public record Price(double inputUsdPerMillion, double outputUsdPerMillion) {}

    public PromptConfig {
        command = List.copyOf(command);
        prices = Map.copyOf(prices);
        if (command.isEmpty()) {
            throw new IllegalArgumentException("executorConfig.prompt.command must not be empty");
        }
    }

    /** Reads {@code executorConfig.prompt} of a workspace pool, given as JSON; the server has validated it. */
    public static PromptConfig of(JsonNode pool) {
        JsonNode node = pool.path("executorConfig").path("prompt");
        List<String> command = new ArrayList<>();
        node.path("command").forEach(word -> command.add(word.asString()));
        Map<String, Price> prices = new LinkedHashMap<>();
        node.path("prices")
                .properties()
                .forEach(e -> prices.put(
                        e.getKey(),
                        new Price(
                                e.getValue().path("inputUsdPerMillion").asDouble(0),
                                e.getValue().path("outputUsdPerMillion").asDouble(0))));
        return new PromptConfig(
                command.isEmpty() ? DEFAULT_COMMAND : command,
                "continue".equals(Json.text(node.get("onContextFailure"))),
                prices);
    }
}
