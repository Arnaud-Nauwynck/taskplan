package org.taskplan.server.watch;

import java.util.Set;
import java.util.function.Predicate;
import org.taskplan.server.core.Event;
import org.taskplan.server.core.PlanPath;
import org.taskplan.server.core.Selectors;

/**
 * Which events a watch receives (PRD-technical.md, Watch implementation): the types, the plans in scope, label and field
 * selectors over the changed object, and an access predicate for the RBAC hook.
 *
 * <p>Plan scope follows the list semantics of inherited reads: a watch on {@code a.b.c} sees the events of {@code a},
 * {@code a.b} and {@code a.b.c}, the plans whose objects it can read. Set {@code includeSubPlans} to also see the
 * sub-plans of each plan.
 *
 * @param types the resource types watched, at least one
 * @param plans the plans in scope; empty means every plan
 * @param includeSubPlans true to match sub-plans of the plans too
 * @param labels label requirements on the changed object (its last state for a delete)
 * @param fields field requirements on the changed object
 * @param access extra predicate, the RBAC hook; {@code e -> true} when no authorization applies
 */
public record WatchFilter(
        Set<String> types,
        Set<String> plans,
        boolean includeSubPlans,
        Selectors.LabelSelector labels,
        Selectors.FieldSelector fields,
        Predicate<Event> access) {

    public WatchFilter {
        types = Set.copyOf(types);
        if (types.isEmpty()) {
            throw new IllegalArgumentException("a watch needs at least one type");
        }
        plans = Set.copyOf(plans);
        labels = labels == null ? Selectors.LabelSelector.NONE : labels;
        fields = fields == null ? Selectors.FieldSelector.NONE : fields;
        access = access == null ? e -> true : access;
    }

    /** A filter on a single type. */
    public WatchFilter(
            String type,
            Set<String> plans,
            boolean includeSubPlans,
            Selectors.LabelSelector labels,
            Selectors.FieldSelector fields,
            Predicate<Event> access) {
        this(Set.of(type), plans, includeSubPlans, labels, fields, access);
    }

    /** Every event of {@code type}, in every plan. */
    public static WatchFilter ofType(String type) {
        return new WatchFilter(type, Set.of(), false, null, null, null);
    }

    /**
     * The event this watch delivers for {@code event}, or {@code null} when it sees nothing of it. The result differs from
     * {@code event} only for a label selector transition (PRD.md, Watch semantics):
     *
     * <ul>
     *   <li>a MODIFIED that stops matching becomes a DELETED with the same object (its new state) and version;
     *   <li>a MODIFIED that starts matching becomes an ADDED;
     *   <li>a MODIFIED matching before and after stays MODIFIED, not matching either way is dropped;
     *   <li>any other event is delivered as is when its object matches now.
     * </ul>
     *
     * A MODIFIED without its previous labels is judged on the new state alone, as before transitions were tracked.
     */
    public Event deliver(Event event) {
        if (!types.contains(event.key().type())) {
            return null;
        }
        if (!plans.isEmpty()
                && plans.stream().noneMatch(p -> inScope(p, event.key().plan()))) {
            return null;
        }
        if (!fields.matches(event.object())) {
            return null;
        }
        Event out = event;
        boolean matchesNow = labels.matches(event.object().labels());
        if (event.type() == Event.EventType.MODIFIED && event.previousLabels() != null) {
            boolean matchedBefore = labels.matches(event.previousLabels());
            if (matchedBefore && !matchesNow) {
                out = new Event(Event.EventType.DELETED, event.key(), event.version(), event.object());
            } else if (!matchedBefore && matchesNow) {
                out = new Event(Event.EventType.ADDED, event.key(), event.version(), event.object());
            } else if (!matchedBefore) {
                return null;
            }
        } else if (!matchesNow) {
            return null;
        }
        return access.test(out) ? out : null;
    }

    private boolean inScope(String plan, String candidate) {
        return candidate.equals(plan) || (includeSubPlans && candidate.startsWith(plan + "."));
    }

    /** The plans whose events a watch on {@code plan} sees: the plan and its ancestors (PlanPath.ancestorsOrSelf). */
    public static Set<String> inheritedScope(String plan) {
        return Set.copyOf(PlanPath.ancestorsOrSelf(plan));
    }
}
