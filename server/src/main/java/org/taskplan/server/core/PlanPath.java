package org.taskplan.server.core;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * Dotted plan paths (PRD.md, Built-in type: plan): {@code a}, {@code a.b}, {@code a.b.c}. The parent of {@code a.b.c} is
 * {@code a.b}; visibility flows from parent to child only.
 */
public final class PlanPath {

    private PlanPath() {}

    /** The parent path, or empty for a top-level plan. */
    public static Optional<String> parent(String plan) {
        ResourceNames.checkPlan(plan);
        int dot = plan.lastIndexOf('.');
        return dot < 0 ? Optional.empty() : Optional.of(plan.substring(0, dot));
    }

    /** The plan itself followed by its ancestors, nearest first: {@code a.b.c}, {@code a.b}, {@code a}. */
    public static List<String> ancestorsOrSelf(String plan) {
        List<String> chain = new ArrayList<>();
        Optional<String> current = Optional.of(ResourceNames.checkPlan(plan));
        while (current.isPresent()) {
            chain.add(current.get());
            current = parent(current.get());
        }
        return List.copyOf(chain);
    }

    /** True when {@code ancestor} is {@code plan} itself or one of its ancestors. */
    public static boolean isAncestorOrSelf(String ancestor, String plan) {
        ResourceNames.checkPlan(ancestor);
        ResourceNames.checkPlan(plan);
        return isWithin(plan, ancestor);
    }

    /**
     * True when {@code plan} is {@code ancestor} itself or one of its sub-plans: the one rule for plan subtrees, and so for
     * visibility (an object is visible from its plan and every sub-plan). For names already validated; see
     * {@link #isAncestorOrSelf} for input that is not.
     */
    public static boolean isWithin(String plan, String ancestor) {
        return plan.equals(ancestor) || plan.startsWith(ancestor + ".");
    }
}
