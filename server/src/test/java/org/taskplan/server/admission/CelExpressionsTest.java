package org.taskplan.server.admission;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.google.protobuf.NullValue;
import org.junit.jupiter.api.Test;
import org.taskplan.server.admission.AdmissionRequest.Verb;
import org.taskplan.server.core.ApiExceptions.InvalidException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

class CelExpressionsTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private static final String PRD_RULE = "object.status != 'completed' || has(object.closeReason)";

    private static AdmissionRequest request(Verb verb, String objectJson, String oldJson) {
        return new AdmissionRequest(
                "uid-1",
                verb,
                "task",
                "p",
                "t1",
                "alice",
                objectJson == null ? null : (ObjectNode) JSON.readTree(objectJson),
                oldJson == null ? null : (ObjectNode) JSON.readTree(oldJson),
                false);
    }

    @Test
    void prdExampleRuleAcceptsAndRejects() {
        CelExpressions cel = new CelExpressions(CelExpressions.DEFAULT_COST_LIMIT);

        assertThat(cel.evaluate(
                        PRD_RULE, request(Verb.CREATE, "{\"status\":\"completed\",\"closeReason\":\"done\"}", null)))
                .isTrue();
        assertThat(cel.evaluate(PRD_RULE, request(Verb.CREATE, "{\"status\":\"completed\"}", null)))
                .isFalse();
        assertThat(cel.evaluate(PRD_RULE, request(Verb.CREATE, "{\"status\":\"started\"}", null)))
                .isTrue();
    }

    @Test
    void variablesSeeTheObjectsAndTheRequest() {
        CelExpressions cel = new CelExpressions(CelExpressions.DEFAULT_COST_LIMIT);
        AdmissionRequest patch = request(Verb.PATCH, "{\"n\":3,\"ratio\":0.5}", "{\"n\":1}");

        assertThat(cel.evaluate("object.n > oldObject.n && object.ratio < 1.0", patch))
                .isTrue();
        assertThat(cel.evaluate("request.verb == 'patch' && request.user.name == 'alice'", patch))
                .isTrue();
        assertThat(cel.evaluate("request.plan == 'p' && request.type == 'task' && request.id == 't1'", patch))
                .isTrue();
        assertThat(cel.evaluate("!request.dryRun", patch)).isTrue();
    }

    @Test
    void secretFieldsAreHidden() {
        CelExpressions cel = new CelExpressions(CelExpressions.DEFAULT_COST_LIMIT);
        ObjectNode stored = (ObjectNode) JSON.readTree("{\"url\":\"u\",\"secret\":\"s3cret\"}");
        AdmissionRequest replace = new AdmissionRequest(
                "uid", Verb.REPLACE, "webhook-subscription", "p", "s", "alice", stored, stored, false);

        assertThat(cel.evaluate("!has(object.secret) && object.secretSet && !has(oldObject.secret)", replace))
                .isTrue();
    }

    @Test
    void deleteHasNoObjectAndCreateHasNoOldObject() {
        CelExpressions cel = new CelExpressions(CelExpressions.DEFAULT_COST_LIMIT);

        assertThat(cel.evaluate("object == null", request(Verb.DELETE, null, "{\"status\":\"open\"}")))
                .isTrue();
        assertThat(cel.evaluate("oldObject == null", request(Verb.CREATE, "{\"status\":\"open\"}", null)))
                .isTrue();
    }

    @Test
    void compileErrorsAreInvalidRequests() {
        CelExpressions cel = new CelExpressions(CelExpressions.DEFAULT_COST_LIMIT);

        assertThatThrownBy(() -> cel.check("object.status =="))
                .isInstanceOf(InvalidException.class)
                .hasMessageContaining("does not compile");
        assertThatThrownBy(() -> cel.check("1 + 2"))
                .isInstanceOf(InvalidException.class)
                .hasMessageContaining("must return bool");
        cel.check(PRD_RULE);
    }

    @Test
    void costLimitStopsARunawayEvaluation() {
        CelExpressions cel = new CelExpressions(50);
        String runaway = "[1,2,3,4,5,6,7,8,9,10].all(x, [1,2,3,4,5,6,7,8,9,10].all(y, x * y > 0))";

        assertThatThrownBy(() -> cel.evaluate(runaway, request(Verb.CREATE, "{}", null)))
                .hasMessageContaining("cost limit");
        // The same expression fits under a generous limit.
        assertThat(new CelExpressions(100_000).evaluate(runaway, request(Verb.CREATE, "{}", null)))
                .isTrue();
    }

    @Test
    void nonBoolResultAtRunTimeIsAnError() {
        CelExpressions cel = new CelExpressions(CelExpressions.DEFAULT_COST_LIMIT);

        // The type checker cannot know this is not a bool, so the check passes and the run does not.
        cel.check("object.title");
        assertThatThrownBy(() -> cel.evaluate("object.title", request(Verb.CREATE, "{\"title\":\"x\"}", null)))
                .hasMessageContaining("must return bool");
    }

    @Test
    void integersAreLongsAndNullsStayNull() {
        JsonNode node = JSON.readTree("{\"a\":1,\"b\":null,\"c\":[true,2.5]}");

        Object value = CelExpressions.toCel(node);

        assertThat(value).isInstanceOf(java.util.Map.class);
        java.util.Map<String, Object> map = castMap(value);
        assertThat(map.get("a")).isEqualTo(1L);
        assertThat(map).containsKey("b");
        assertThat(map.get("b")).isEqualTo(NullValue.NULL_VALUE);
        assertThat(map.get("c")).isEqualTo(java.util.List.of(true, 2.5));
    }

    @SuppressWarnings("unchecked")
    private static java.util.Map<String, Object> castMap(Object value) {
        assertThat(value).isInstanceOf(java.util.Map.class);
        return (java.util.Map<String, Object>) value;
    }

    @Test
    void costLimitMustBePositive() {
        assertThatThrownBy(() -> new CelExpressions(0)).isInstanceOf(IllegalArgumentException.class);
    }
}
