package org.taskplan.server.core;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/** RFC 7396 examples, applied to JSON objects. */
class MergePatchTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    @Test
    void rfc7396Examples() {
        assertApplied("{\"a\":\"b\"}", "{\"a\":\"c\"}", "{\"a\":\"c\"}");
        assertApplied("{\"a\":\"b\"}", "{\"b\":\"c\"}", "{\"a\":\"b\",\"b\":\"c\"}");
        assertApplied("{\"a\":\"b\"}", "{\"a\":null}", "{}");
        assertApplied("{\"a\":\"b\",\"b\":\"c\"}", "{\"a\":null}", "{\"b\":\"c\"}");
        assertApplied("{\"a\":[{\"b\":\"c\"}]}", "{\"a\":[1]}", "{\"a\":[1]}");
        assertApplied("{\"a\":\"b\"}", "{\"a\":[1]}", "{\"a\":[1]}");
        assertApplied("{\"a\":{\"b\":\"c\"}}", "{\"a\":{\"b\":\"d\",\"c\":null}}", "{\"a\":{\"b\":\"d\"}}");
        assertApplied("{\"a\":\"b\"}", "{\"a\":{\"x\":null,\"y\":\"z\"}}", "{\"a\":{\"y\":\"z\"}}");
    }

    private static void assertApplied(String target, String patch, String expected) {
        ObjectNode result = MergePatch.apply((ObjectNode) JSON.readTree(target), (ObjectNode) JSON.readTree(patch));
        JsonNode want = JSON.readTree(expected);
        assertThat(result).isEqualTo(want);
    }
}
