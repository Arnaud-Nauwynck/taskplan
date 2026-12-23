package org.taskplan.server.core;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

class SecretFieldsTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final Instant NOW = Instant.parse("2026-12-23T10:00:00Z");

    private static ObjectNode json(String text) {
        return (ObjectNode) JSON.readTree(text);
    }

    private static Resource resource(String type, String body) {
        return new Resource(
                type,
                "root",
                "r",
                3,
                NOW,
                NOW,
                "u",
                "u",
                Map.of("a", "b"),
                null,
                json(body),
                List.of(new OwnerReference("task", "t1")),
                List.of("example/hold"),
                NOW);
    }

    private static AuditRecord record(String type, String patch) {
        return new AuditRecord(3, NOW, "u", AuditRecord.PATCH, type, "root", "r", JSON.readTree(patch), null, null);
    }

    @Test
    void subscriptionShowsSecretSetInsteadOfTheSecretAndKeepsTheRest() {
        Resource stored = resource("webhook-subscription", "{\"url\":\"u\",\"secret\":\"s3cret\"}");

        Resource shown = SecretFields.redact(stored);

        assertThat(shown.body()).isEqualTo(json("{\"url\":\"u\",\"secretSet\":true}"));
        assertThat(shown.ownerReferences()).isEqualTo(stored.ownerReferences());
        assertThat(shown.finalizers()).isEqualTo(stored.finalizers());
        assertThat(shown.deletionTime()).isEqualTo(NOW);
        assertThat(stored.body().get("secret").stringValue()).isEqualTo("s3cret");
        assertThat(SecretFields.redact(resource("webhook-subscription", "{\"url\":\"u\"}"))
                        .body())
                .isEqualTo(json("{\"url\":\"u\",\"secretSet\":false}"));
    }

    @Test
    void apiKeyLosesItsHashAndOtherTypesAreUntouched() {
        assertThat(SecretFields.redact(resource("api-key", "{\"prefix\":\"tp_a\",\"secretHash\":\"beef\"}"))
                        .body())
                .isEqualTo(json("{\"prefix\":\"tp_a\"}"));
        Resource task = resource("task", "{\"secret\":\"mine\",\"secretHash\":\"x\"}");
        assertThat(SecretFields.redact(task)).isSameAs(task);
    }

    @Test
    void auditRecordsHoldNoSecretValue() {
        JsonNode created = record(
                        "webhook-subscription",
                        "[{\"op\":\"add\",\"path\":\"\",\"value\":{\"url\":\"u\",\"secret\":\"s3cret\"}}]")
                .patch();
        assertThat(created.get(0).get("value")).isEqualTo(json("{\"url\":\"u\",\"secretSet\":true}"));

        JsonNode rotated = record(
                        "webhook-subscription",
                        "[{\"op\":\"replace\",\"path\":\"/secret\",\"value\":\"s3cret\"},"
                                + "{\"op\":\"replace\",\"path\":\"/url\",\"value\":\"v\"}]")
                .patch();
        assertThat(rotated.get(0).get("path").stringValue()).isEqualTo("/secret");
        assertThat(rotated.get(0).get("value").stringValue()).isEqualTo(SecretFields.MASK);
        assertThat(rotated.get(1).get("value").stringValue()).isEqualTo("v");
    }

    @Test
    void readingARecordBackKeepsSecretSet() {
        AuditRecord first = record(
                "webhook-subscription",
                "[{\"op\":\"remove\",\"path\":\"\",\"value\":{\"url\":\"u\",\"secret\":\"s3cret\"}}]");
        AuditRecord again = AuditRecord.fromJsonNode(first.toJsonNode());
        assertThat(again).isEqualTo(first);
    }

    @Test
    void anOldRecordIsRedactedWhenItIsRead() {
        ObjectNode line = record("api-key", "[]").toJsonNode();
        line.set(
                "patch",
                JSON.readTree(
                        "[{\"op\":\"add\",\"path\":\"\",\"value\":{\"prefix\":\"tp_a\",\"secretHash\":\"beef\"}}]"));
        assertThat(AuditRecord.fromJsonNode(line).toJsonLine()).doesNotContain("secretHash", "beef");
    }
}
