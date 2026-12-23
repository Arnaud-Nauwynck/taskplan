package org.taskplan.server.security;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigInteger;
import java.time.Instant;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.taskplan.server.core.Resource;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

class ApiKeysTest {

    private static final Instant NOW = Instant.parse("2026-12-22T10:00:00Z");

    private static Resource key(ObjectNode body) {
        return new Resource(
                ApiKeys.TYPE, "root", "ci-key", 3, NOW, NOW, "user:admin", "user:admin", Map.of(), null, body);
    }

    @Test
    void secretsHaveTheMarkerAndFortyThreeBase62Digits() {
        Set<String> seen = new java.util.HashSet<>();
        for (int i = 0; i < 200; i++) {
            String secret = ApiKeys.newSecret();
            assertThat(secret).matches("tp_[0-9A-Za-z]{43}");
            seen.add(secret);
        }
        assertThat(seen).hasSize(200);
    }

    @Test
    void base62EncodesZeroAndTheLargestSecretValueWithinItsDigits() {
        assertThat(ApiKeys.toBase62(BigInteger.ZERO)).isEqualTo("0".repeat(43));
        BigInteger max = BigInteger.ONE.shiftLeft(256).subtract(BigInteger.ONE);
        assertThat(ApiKeys.toBase62(max)).hasSize(43).matches("[0-9A-Za-z]{43}");
    }

    @Test
    void prefixIsTheMarkerAndEightCharacters() {
        String secret = ApiKeys.newSecret();
        assertThat(ApiKeys.prefixOf(secret)).isEqualTo(secret.substring(0, 11));
        assertThat(ApiKeys.looksLikeKey(secret)).isTrue();
        assertThat(ApiKeys.looksLikeKey("tp_")).isFalse();
        assertThat(ApiKeys.looksLikeKey("not-a-key-at-all")).isFalse();
    }

    @Test
    void redactRemovesTheHashFromACopyOnly() {
        ObjectNode body = JsonNodeFactory.instance.objectNode();
        body.put("serviceAccount", "ci");
        body.put("prefix", "tp_abcdefgh");
        body.put("secretHash", "deadbeef");
        Resource stored = key(body);

        Resource shown = ApiKeys.redact(stored);

        assertThat(shown.body().has("secretHash")).isFalse();
        assertThat(shown.body().get("prefix").stringValue()).isEqualTo("tp_abcdefgh");
        assertThat(stored.body().has("secretHash")).isTrue();
    }

    @Test
    void redactLeavesOtherTypesUntouched() {
        ObjectNode body = JsonNodeFactory.instance.objectNode();
        body.put("secretHash", "not-a-key");
        Resource other = new Resource("task", "root", "t1", 1, NOW, NOW, "u", "u", Map.of(), null, body);
        assertThat(ApiKeys.redact(other)).isSameAs(other);
    }

    @Test
    void patchMayNotSetServerFields() {
        ObjectNode patch = JsonNodeFactory.instance.objectNode();
        patch.put("lastUsedTime", "2026-12-22T10:00:00Z");
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> ApiKeys.checkPatch(patch))
                .isInstanceOf(org.taskplan.server.core.ApiExceptions.InvalidException.class);

        ObjectNode labels = JsonNodeFactory.instance.objectNode();
        labels.put("team", "ci");
        ApiKeys.checkPatch(labels);
    }
}
