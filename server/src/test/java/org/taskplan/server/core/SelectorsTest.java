package org.taskplan.server.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.taskplan.server.core.ApiExceptions.InvalidException;
import org.taskplan.server.core.Selectors.FieldSelector;
import org.taskplan.server.core.Selectors.LabelSelector;
import org.taskplan.server.core.Selectors.SortKey;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

class SelectorsTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private static Resource resource(Map<String, String> labels, String body) {
        ObjectNode node = (ObjectNode) JSON.readTree(body);
        Instant t = Instant.parse("2026-12-19T09:00:00.500Z");
        return new Resource("task", "proj", "t1", 7, t, t, "a", "a", labels, null, node);
    }

    @Test
    void labelSelectorSupportsEveryKubernetesOperator() {
        Map<String, String> labels = Map.of("ready", "true", "pool", "x");

        assertThat(LabelSelector.parse("ready=true").matches(labels)).isTrue();
        assertThat(LabelSelector.parse("ready==true").matches(labels)).isTrue();
        assertThat(LabelSelector.parse("ready!=true").matches(labels)).isFalse();
        assertThat(LabelSelector.parse("ready!=false").matches(labels)).isTrue();
        assertThat(LabelSelector.parse("pool").matches(labels)).isTrue();
        assertThat(LabelSelector.parse("!pool").matches(labels)).isFalse();
        assertThat(LabelSelector.parse("!gone").matches(labels)).isTrue();
        assertThat(LabelSelector.parse("pool in (x,y)").matches(labels)).isTrue();
        assertThat(LabelSelector.parse("pool notin (x,y)").matches(labels)).isFalse();
        assertThat(LabelSelector.parse("gone notin (x)").matches(labels)).isTrue();
        assertThat(LabelSelector.parse("ready=true, pool in (x, y)").matches(labels))
                .isTrue();
        assertThat(LabelSelector.parse("ready=true,pool=z").matches(labels)).isFalse();
    }

    @Test
    void invalidLabelSelectorsAreRejected() {
        for (String bad : new String[] {"a=b,", "=b", "a=b c", "a in (x", "!", "k=bad value", "a in ()x"}) {
            assertThatThrownBy(() -> LabelSelector.parse(bad)).as(bad).isInstanceOf(InvalidException.class);
        }
        assertThat(LabelSelector.parse("   ")).isEqualTo(LabelSelector.NONE);
    }

    @Test
    void fieldSelectorComparesTextNumbersTimesAndListMembership() {
        Resource r = resource(Map.of(), "{\"status\":\"started\",\"priority\":3,\"blockedBy\":[\"d:1\",\"d:2\"]}");

        assertThat(FieldSelector.parse("status=started").matches(r)).isTrue();
        assertThat(FieldSelector.parse("status!=started").matches(r)).isFalse();
        assertThat(FieldSelector.parse("priority>2,priority<=3").matches(r)).isTrue();
        assertThat(FieldSelector.parse("priority>3").matches(r)).isFalse();
        assertThat(FieldSelector.parse("blockedBy=d:2").matches(r)).isTrue();
        assertThat(FieldSelector.parse("blockedBy=d:9").matches(r)).isFalse();
        assertThat(FieldSelector.parse("blockedBy!=d:9").matches(r)).isTrue();
        assertThat(FieldSelector.parse("version=7").matches(r)).isTrue();
        assertThat(FieldSelector.parse("createdTime>2026-12-19T08:59:59Z").matches(r))
                .isTrue();
        assertThat(FieldSelector.parse("createdTime<2026-12-19T09:00:00Z").matches(r))
                .isFalse();
        assertThat(FieldSelector.parse("missing!=x").matches(r)).isTrue();
        assertThat(FieldSelector.parse("missing=x").matches(r)).isFalse();
    }

    @Test
    void invalidFieldSelectorsAreRejected() {
        assertThatThrownBy(() -> FieldSelector.parse("status")).isInstanceOf(InvalidException.class);
        assertThatThrownBy(() -> FieldSelector.parse("status=a,=b")).isInstanceOf(InvalidException.class);
        assertThatThrownBy(() -> FieldSelector.parse("createdTime>yesterday")).isInstanceOf(InvalidException.class);
    }

    @Test
    void fieldSelectorsTakeInAndQuotedValues() {
        Resource r = resource(Map.of(), "{\"status\":\"started\",\"note\":\"a,b) \\\"c\\\" \\\\d\"}");

        assertThat(FieldSelector.parse("status in (completed, started)").matches(r))
                .isTrue();
        assertThat(FieldSelector.parse("status in(completed),id=t1").matches(r)).isFalse();
        assertThat(FieldSelector.parse("note=\"a,b) \\\"c\\\" \\\\d\",status=started")
                        .matches(r))
                .isTrue();
        assertThat(FieldSelector.parse("note=" + Selectors.quote("a,b) \"c\" \\d"))
                        .matches(r))
                .isTrue();
        assertThat(FieldSelector.parse("status in (\"a,b\")").canonical())
                .isNotEqualTo(FieldSelector.parse("status in (a,b)").canonical());
        for (String bad : new String[] {
            "status in ()",
            "status in (a,)",
            "status in (a",
            "status notin (a)",
            "status in a",
            "note=a b",
            "note=a(b",
            "note=a+b",
            "note=\"open",
            "id>t1",
            "createdBy<=z"
        }) {
            assertThatThrownBy(() -> FieldSelector.parse(bad)).as(bad).isInstanceOf(InvalidException.class);
        }
    }

    @Test
    void labelSelectorsShareTheTokenizer() {
        assertThat(LabelSelector.parse("pool in (\"x\",y),ready").matches(Map.of("pool", "x", "ready", "")))
                .isTrue();
        assertThatThrownBy(() -> LabelSelector.parse("pool=\"x,y\"")).isInstanceOf(InvalidException.class);
        assertThatThrownBy(() -> LabelSelector.parse("pool>1")).isInstanceOf(InvalidException.class);
    }

    @Test
    void sortKeysParseDescendingPrefixAndRejectListPaths() {
        assertThat(SortKey.parse("priority,-createdTime"))
                .containsExactly(new SortKey("priority", false), new SortKey("createdTime", true));
        assertThat(SortKey.parse(null)).isEmpty();
        assertThatThrownBy(() -> SortKey.parse("blockedBy[]")).isInstanceOf(InvalidException.class);
        assertThatThrownBy(() -> SortKey.parse("-")).isInstanceOf(InvalidException.class);
    }

    @Test
    void labelEqualityMapsToEqualityRequirements() {
        assertThat(LabelSelector.equalTo(Map.of("area", "api")).matches(Map.of("area", "api")))
                .isTrue();
        assertThat(FieldSelector.equalTo(Map.of("status", "open")).matches(resource(Map.of(), "{\"status\":\"open\"}")))
                .isTrue();
        assertThat(Selectors.systemFields()).contains("createdTime", "version").doesNotContain("labels");
        assertThat(Set.of(Selectors.Kind.values())).hasSize(3);
    }
}
