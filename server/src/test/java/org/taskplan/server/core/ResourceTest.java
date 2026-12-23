package org.taskplan.server.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Map;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

class ResourceTest {

    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    private static Resource sample(ObjectNode body) {
        return new Resource(
                "task",
                "proj.feature-x",
                "2026-12-19:123",
                1042,
                Instant.parse("2026-12-19T09:00:00Z"),
                Instant.parse("2026-12-19T09:15:00Z"),
                "agent-1",
                "agent-2",
                Map.of("area", "api", "ready", "true"),
                Instant.parse("2026-12-19T10:00:00Z"),
                body);
    }

    private static ObjectNode body(String json) {
        return (ObjectNode) MAPPER.readTree(json);
    }

    @Test
    void roundTripFlattensBodyFieldsAtTopLevel() {
        Resource r = sample(body("{\"title\":\"Add lease\",\"blockedBy\":[\"2026-12-19:97\"],\"priority\":1}"));

        String json = ResourceCodec.toJson(r);
        JsonNode flat = MAPPER.readTree(json);

        assertThat(flat.get("title").stringValue()).isEqualTo("Add lease");
        assertThat(flat.get("version").longValue()).isEqualTo(1042L);
        assertThat(flat.get("labels").get("area").stringValue()).isEqualTo("api");
        assertThat(flat.get("expireTime").stringValue()).isEqualTo("2026-12-19T10:00:00Z");
        assertThat(ResourceCodec.fromJson(json.getBytes(StandardCharsets.UTF_8)))
                .isEqualTo(r);
    }

    @Test
    void omitsEmptyLabelsAndAbsentExpireTime() {
        Resource r = new Resource(
                "comment",
                "proj",
                "note-1",
                0,
                Instant.parse("2026-12-19T09:00:00Z"),
                Instant.parse("2026-12-19T09:00:00Z"),
                "agent-1",
                "agent-1",
                null,
                null,
                body("{}"));

        JsonNode flat = MAPPER.readTree(ResourceCodec.toJson(r));

        assertThat(flat.has("labels")).isFalse();
        assertThat(flat.has("expireTime")).isFalse();
        assertThat(ResourceCodec.fromJson(ResourceCodec.toJson(r).getBytes(StandardCharsets.UTF_8)))
                .isEqualTo(r);
    }

    @Test
    void bodyIsCopiedOnConstructionAndAccess() {
        ObjectNode original = body("{\"title\":\"a\"}");
        Resource r = sample(original);
        original.put("title", "changed");
        r.body().put("title", "changed too");

        assertThat(r.body().get("title").stringValue()).isEqualTo("a");
    }

    @Test
    void bodyWithSystemFieldIsRejected() {
        assertThatThrownBy(() -> sample(body("{\"version\":5}")))
                .isInstanceOf(ResourceValidationException.class)
                .hasMessageContaining("system field 'version'");
    }

    @Test
    void clientInputAcceptsLabelsAndExpireTimeButRejectsServerFields() {
        byte[] input = "{\"title\":\"x\",\"labels\":{\"area\":\"api\"},\"expireTime\":\"2026-12-19T10:00:00Z\"}"
                .getBytes(StandardCharsets.UTF_8);

        ResourceCodec.Input parsed = ResourceCodec.parseInput(input, ResourceCodec.DEFAULT_MAX_BODY_BYTES);

        assertThat(parsed.labels()).containsEntry("area", "api");
        assertThat(parsed.expireTime()).isEqualTo(Instant.parse("2026-12-19T10:00:00Z"));
        assertThat(parsed.body().properties()).hasSize(1);

        for (String field : Resource.SERVER_FIELDS) {
            byte[] bad = ("{\"" + field + "\":\"x\"}").getBytes(StandardCharsets.UTF_8);
            assertThatThrownBy(() -> ResourceCodec.parseInput(bad, ResourceCodec.DEFAULT_MAX_BODY_BYTES))
                    .as(field)
                    .isInstanceOf(ResourceValidationException.class)
                    .hasMessageContaining("'" + field + "' is set by the server");
        }
    }

    @Test
    void clientInputRejectsOversizedAndMalformedBodies() {
        byte[] big = new byte[2048];
        java.util.Arrays.fill(big, (byte) ' ');
        assertThatThrownBy(() -> ResourceCodec.parseInput(big, 1024)).hasMessageContaining("exceeds 1024 bytes");
        assertThatThrownBy(() -> ResourceCodec.parseInput("[1]".getBytes(StandardCharsets.UTF_8), 1024))
                .hasMessageContaining("must be a JSON object");
        assertThatThrownBy(() -> ResourceCodec.parseInput("{".getBytes(StandardCharsets.UTF_8), 1024))
                .hasMessageContaining("not valid JSON");
    }

    @Test
    void invalidNamesAreRejectedWithClearMessages() {
        assertThatThrownBy(() -> ResourceNames.checkType("Task")).hasMessageContaining("type must match");
        assertThatThrownBy(() -> ResourceNames.checkPlan("proj..x")).hasMessageContaining("plan must be a dotted path");
        assertThatThrownBy(() -> ResourceNames.checkPlan("Proj")).hasMessageContaining("plan must be a dotted path");
        assertThatThrownBy(() -> ResourceNames.checkId("2026-12-19:")).hasMessageContaining("id must be a day id");
        assertThatThrownBy(() -> ResourceNames.checkId("-bad")).hasMessageContaining("id must be a day id");
    }

    @Test
    void validNamesAreAccepted() {
        assertThat(ResourceNames.checkType("task")).isEqualTo("task");
        assertThat(ResourceNames.checkPlan("proj")).isEqualTo("proj");
        assertThat(ResourceNames.checkPlan("proj.feature-x.sub")).isEqualTo("proj.feature-x.sub");
        assertThat(ResourceNames.checkId("2026-12-19:123")).isEqualTo("2026-12-19:123");
        assertThat(ResourceNames.checkId("host/repo/slot-1")).isEqualTo("host/repo/slot-1");
    }

    @Test
    void labelRulesFollowKubernetesLimits() {
        assertThat(ResourceNames.checkLabels(Map.of("example.com/area", "api", "empty", "")))
                .containsEntry("example.com/area", "api")
                .containsEntry("empty", "");

        assertThatThrownBy(() -> ResourceNames.checkLabels(Map.of("k", "a".repeat(64))))
                .hasMessageContaining("label value");
        assertThatThrownBy(() -> ResourceNames.checkLabels(Map.of("-k", "v"))).hasMessageContaining("label key name");
        assertThatThrownBy(() -> ResourceNames.checkLabels(Map.of("Bad_Prefix/k", "v")))
                .hasMessageContaining("prefix must be a DNS subdomain");
        assertThatThrownBy(() -> ResourceNames.checkLabels(Map.of("k", "bad value")))
                .hasMessageContaining("label value");
        // a canonical day id is a valid value (comment labels.task), a near miss is not
        assertThat(ResourceNames.checkLabels(Map.of("task", "2026-12-22:7"))).containsEntry("task", "2026-12-22:7");
        assertThatThrownBy(() -> ResourceNames.checkLabels(Map.of("task", ":7")))
                .hasMessageContaining("label value");
    }

    @Test
    void resourceValidatesEnvelope() {
        assertThatThrownBy(() -> new Resource(
                        "task", "proj", "1", -1, Instant.EPOCH, Instant.EPOCH, "a", "a", null, null, body("{}")))
                .hasMessageContaining("version must be non-negative");
        assertThatThrownBy(() -> new Resource(
                        "task", "proj", "1", 0, Instant.EPOCH, Instant.EPOCH, " ", "a", null, null, body("{}")))
                .hasMessageContaining("createdBy");
    }

    @Test
    void expiredResourcesAreTreatedAsAbsent() {
        Resource r = sample(body("{}"));

        assertThat(r.isExpired(Instant.parse("2026-12-19T09:59:59Z"))).isFalse();
        assertThat(r.isExpired(Instant.parse("2026-12-19T10:00:00Z"))).isTrue();
    }
}
