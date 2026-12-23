package org.taskplan.server.core;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

class JsonDiffTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private static JsonNode json(String text) {
        return JSON.readTree(text);
    }

    @Test
    void equalDocumentsGiveAnEmptyPatch() {
        assertThat(JsonDiff.diff(json("{\"a\":1}"), json("{\"a\":1}"))).isEmpty();
    }

    @Test
    void addRemoveAndReplaceAreReportedPerMember() {
        JsonNode patch = JsonDiff.diff(
                json("{\"a\":1,\"b\":{\"c\":2},\"gone\":true}"), json("{\"a\":2,\"b\":{\"c\":2,\"d\":3}}"));

        assertThat(patch).hasSize(3);
        assertThat(patch.get(0).get("op").stringValue()).isEqualTo("replace");
        assertThat(patch.get(0).get("path").stringValue()).isEqualTo("/a");
        assertThat(patch.get(0).get("value").intValue()).isEqualTo(2);
        assertThat(patch.get(1).get("op").stringValue()).isEqualTo("add");
        assertThat(patch.get(1).get("path").stringValue()).isEqualTo("/b/d");
        assertThat(patch.get(2).get("op").stringValue()).isEqualTo("remove");
        assertThat(patch.get(2).get("path").stringValue()).isEqualTo("/gone");
    }

    @Test
    void pointerTokensAreEscaped() {
        JsonNode patch = JsonDiff.diff(json("{\"a/b\":1,\"c~d\":1}"), json("{\"a/b\":2,\"c~d\":2}"));

        assertThat(patch).extracting(n -> n.get("path").stringValue()).containsExactly("/a~1b", "/c~0d");
    }
}
