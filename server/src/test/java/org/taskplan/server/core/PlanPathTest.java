package org.taskplan.server.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import org.junit.jupiter.api.Test;

class PlanPathTest {

    @Test
    void parentAndAncestorsAreSelfFirst() {
        assertThat(PlanPath.parent("a.b.c")).contains("a.b");
        assertThat(PlanPath.parent("a")).isEmpty();
        assertThat(PlanPath.ancestorsOrSelf("a.b.c")).isEqualTo(List.of("a.b.c", "a.b", "a"));
        assertThat(PlanPath.ancestorsOrSelf("a")).isEqualTo(List.of("a"));
    }

    @Test
    void ancestorOrSelfFollowsTheVisibilityTable() {
        assertThat(PlanPath.isAncestorOrSelf("a", "a.b.c")).isTrue();
        assertThat(PlanPath.isAncestorOrSelf("a.b", "a.b.c")).isTrue();
        assertThat(PlanPath.isAncestorOrSelf("a.b.c", "a.b.c")).isTrue();
        assertThat(PlanPath.isAncestorOrSelf("a.b.c", "a.b")).isFalse();
        assertThat(PlanPath.isAncestorOrSelf("a.d", "a.b.c")).isFalse();
        // A shared prefix is not an ancestor: "ab" is not a parent of "a.b".
        assertThat(PlanPath.isAncestorOrSelf("a", "ab")).isFalse();
    }

    @Test
    void invalidPathsAreRejected() {
        assertThatThrownBy(() -> PlanPath.ancestorsOrSelf("a..b")).isInstanceOf(ResourceValidationException.class);
        assertThatThrownBy(() -> PlanPath.parent("Bad")).isInstanceOf(ResourceValidationException.class);
    }
}
