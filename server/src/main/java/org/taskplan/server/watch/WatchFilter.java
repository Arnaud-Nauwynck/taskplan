package org.taskplan.server.watch;

import java.util.Map;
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
 * @param fields field requirements on the changed object (its last state for a delete)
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
     * {@code event} only for a transition of the label and field selectors, taken together
     * (PRD.md, Watch semantics):
     *
     * <ul>
     *   <li>a MODIFIED that stops matching becomes a DELETED with the same object (its new state) and version;
     *   <li>a MODIFIED that starts matching becomes an ADDED;
     *   <li>a MODIFIED matching before and after stays MODIFIED, not matching either way is dropped;
     *   <li>any other event is delivered as is when its object matches now.
     * </ul>
     *
     * An event recorded before its previous labels or fields were tracked is judged on the new state alone for that part.
     */
    public Event deliver(Event event) {
        if (!types.contains(event.key().type())) {
            return null;
        }
        if (!plans.isEmpty()
                && plans.stream().noneMatch(p -> inScope(p, event.key().plan()))) {
            return null;
        }
        Event out = event;
        boolean matchesNow = labels.matches(event.object().labels()) && fields.matches(event.object());
        boolean matchedBefore = event.type() == Event.EventType.MODIFIED ? matchedBefore(event) : matchesNow;
        if (matchedBefore && !matchesNow) {
            out = new Event(Event.EventType.DELETED, event.key(), event.version(), event.object());
        } else if (!matchedBefore && matchesNow) {
            out = new Event(Event.EventType.ADDED, event.key(), event.version(), event.object());
        } else if (!matchesNow) {
            return null;
        }
        return access.test(out) ? out : null;
    }

    /** Whether the object matched both selectors before a MODIFIED; a part whose previous state is unknown is judged now. */
    private boolean matchedBefore(Event event) {
        Map<String, String> labelsBefore =
                event.previousLabels() == null ? event.object().labels() : event.previousLabels();
        if (!labels.matches(labelsBefore)) {
            return false;
        }
        // the previous object is only rebuilt when the write changed a selected field
        boolean selectedFieldChanged = event.previousFields() != null
                && fields.requirements().stream()
                        .anyMatch(r -> event.previousFields().has(r.path().split("\\.", 2)[0]));
        return fields.matches(selectedFieldChanged ? event.previous() : event.object());
    }

    private boolean inScope(String plan, String candidate) {
        return includeSubPlans ? PlanPath.isWithin(candidate, plan) : candidate.equals(plan);
    }

    /** The plans whose events a watch on {@code plan} sees: the plan and its ancestors (PlanPath.ancestorsOrSelf). */
    public static Set<String> inheritedScope(String plan) {
        return Set.copyOf(PlanPath.ancestorsOrSelf(plan));
    }
}
