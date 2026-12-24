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
        assertThat(PlanPath.ancestorsOrSelf("a.b.c")).isEqualTo(List.of("a.b.c", "a.b", "a", "root"));
        assertThat(PlanPath.ancestorsOrSelf("a")).isEqualTo(List.of("a", "root"));
        assertThat(PlanPath.ancestorsOrSelf("root")).isEqualTo(List.of("root"));
    }

    @Test
    void theRootPlanIsTheImplicitAncestorOfEveryPlan() {
        assertThat(PlanPath.isAncestorOrSelf("root", "a.b.c")).isTrue();
        assertThat(PlanPath.isWithin("a", "root")).isTrue();
        assertThat(PlanPath.isAncestorOrSelf("a", "root")).isFalse();
        // only the plan named "root" itself: a shared prefix is no root
        assertThat(PlanPath.isAncestorOrSelf("roots", "a")).isFalse();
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
