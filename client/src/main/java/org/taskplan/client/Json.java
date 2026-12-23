package org.taskplan.client;

import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

/**
 * Shared JSON configuration for every Java client of the taskplan API (CLI, runner, operators).
 *
 * <p>Clients ignore unknown fields so that additive API changes never break them (PRD.md, API versioning: client
 * obligations).
 */
public final class Json {

    private static final JsonMapper MAPPER = JsonMapper.builder()
            .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
            .build();

    private Json() {}

    /** The shared, thread-safe mapper. */
    public static JsonMapper mapper() {
        return MAPPER;
    }

    /** Serializes {@code value} as compact JSON, or indented JSON when {@code pretty} is set. */
    public static String write(Object value, boolean pretty) {
        return pretty
                ? MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(value)
                : MAPPER.writeValueAsString(value);
    }
}
