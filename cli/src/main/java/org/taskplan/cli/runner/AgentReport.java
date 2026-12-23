package org.taskplan.cli.runner;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.taskplan.client.Json;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;

/**
 * What the agent CLI reported on stdout: one result object ({@code claude -p --output-format json}), or a stream of
 * events, one per line or in an array, ending with it ({@code stream-json}). The result object has
 * {@code "type": "result"} or, without a type, a {@code result} string. Every member but {@code result} is optional.
 *
 * @param summary the final message, or null
 * @param error whether the agent marked its result as an error ({@code is_error})
 * @param inputTokens input tokens including cache writes and reads, or null
 */
record AgentReport(String summary, boolean error, String model, Long inputTokens, Long outputTokens, Double costUsd) {

    /** The report in {@code stdout}, or null when there is no result object in it. */
    static AgentReport parse(String stdout) {
        JsonNode result = null;
        String model = null;
        for (JsonNode event : events(stdout)) {
            String type = Json.text(event.get("type"));
            if ("result".equals(type) || (type == null && event.path("result").isString())) {
                result = event;
            }
            // stream-json names the model in its init and assistant events.
            String named =
                    Json.text(event.has("message") ? event.path("message").get("model") : event.get("model"));
            model = named != null ? named : model;
        }
        if (result == null) {
            return null;
        }
        JsonNode usage = result.path("usage");
        Long input = sum(usage, "input_tokens", "cache_creation_input_tokens", "cache_read_input_tokens");
        Long output = sum(usage, "output_tokens");
        JsonNode cost = result.has("total_cost_usd") ? result.get("total_cost_usd") : result.get("cost_usd");
        String reported = Json.text(result.get("model"));
        if (reported == null) {
            reported = mainModel(result.path("modelUsage"));
        }
        return new AgentReport(
                Json.text(result.get("result")),
                result.path("is_error").asBoolean(false),
                reported != null ? reported : model,
                input,
                output,
                cost != null && cost.isNumber() && cost.asDouble() >= 0 ? cost.asDouble() : null);
    }

    private static List<JsonNode> events(String stdout) {
        List<JsonNode> events = new ArrayList<>();
        JsonNode whole = read(stdout);
        if (whole != null && whole.isObject()) {
            events.add(whole);
        } else if (whole != null && whole.isArray()) {
            whole.forEach(events::add);
        } else {
            stdout.lines()
                    .map(AgentReport::read)
                    .filter(node -> node != null && node.isObject())
                    .forEach(events::add);
        }
        return events;
    }

    /** The single JSON value of {@code json}, or null when it is not exactly one. */
    private static JsonNode read(String json) {
        try {
            return Json.mapper()
                    .reader()
                    .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                    .readTree(json);
        } catch (JacksonException e) {
            return null;
        }
    }

    /** The model of a {@code modelUsage} map that wrote the most: helper models write little. */
    private static String mainModel(JsonNode modelUsage) {
        String model = null;
        long most = -1;
        for (Map.Entry<String, JsonNode> entry : modelUsage.properties()) {
            long tokens = entry.getValue().path("outputTokens").asLong(0);
            if (tokens > most) {
                most = tokens;
                model = entry.getKey();
            }
        }
        return model;
    }

    private static Long sum(JsonNode usage, String... names) {
        Long total = null;
        for (String name : names) {
            JsonNode value = usage.get(name);
            if (value != null && value.isNumber() && value.asLong() >= 0) {
                total = (total == null ? 0 : total) + value.asLong();
            }
        }
        return total;
    }
}
