package org.taskplan.server.core;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * Dotted plan paths (PRD.md, Built-in type: plan): {@code a}, {@code a.b}, {@code a.b.c}. The parent of {@code a.b.c} is
 * {@code a.b}; visibility flows from parent to child only. The server root plan {@link #ROOT} is the implicit ancestor of
 * every plan, so its objects are visible server-wide.
 */
public final class PlanPath {

    /** The server root plan: the implicit ancestor of every plan (PRD.md, Server root plan). */
    public static final String ROOT = "root";

    private PlanPath() {}

    /** The parent in the dotted path, or empty for a one-segment plan: its implicit parent {@link #ROOT} is not named. */
    public static Optional<String> parent(String plan) {
        ResourceNames.checkPlan(plan);
        int dot = plan.lastIndexOf('.');
        return dot < 0 ? Optional.empty() : Optional.of(plan.substring(0, dot));
    }

    /** The plan itself followed by its ancestors, nearest first: {@code a.b.c}, {@code a.b}, {@code a}, {@code root}. */
    public static List<String> ancestorsOrSelf(String plan) {
        List<String> chain = new ArrayList<>();
        Optional<String> current = Optional.of(ResourceNames.checkPlan(plan));
        while (current.isPresent()) {
            chain.add(current.get());
            current = parent(current.get());
        }
        if (!chain.contains(ROOT)) {
            chain.add(ROOT);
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
        return coversEveryPlan(ancestor) || plan.equals(ancestor) || plan.startsWith(ancestor + ".");
    }

    /**
     * True when the subtree of {@code plan} is the whole server. A store that selects subtrees by name prefix or by path
     * must ask this first: the plans under {@link #ROOT} do not carry its name.
     */
    public static boolean coversEveryPlan(String plan) {
        return ROOT.equals(plan);
    }
}
