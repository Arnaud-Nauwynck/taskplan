package org.taskplan.client;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

class JsonTest {

    record Version(String version) {}

    @Test
    void writesCompactAndPrettyJson() {
        Map<String, Object> value = new LinkedHashMap<>();
        value.put("id", "2026-12-19:123");
        value.put("priority", 1);

        assertThat(Json.write(value, false)).isEqualTo("{\"id\":\"2026-12-19:123\",\"priority\":1}");
        assertThat(Json.write(value, true)).contains("\n").contains("\"priority\" : 1");
    }

    @Test
    void ignoresUnknownFieldsWhenReadingRecords() {
        Version v = Json.mapper().readValue("{\"version\":\"1.0\",\"extra\":true}", Version.class);

        assertThat(v.version()).isEqualTo("1.0");
    }
}
