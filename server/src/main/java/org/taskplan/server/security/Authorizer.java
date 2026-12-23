package org.taskplan.server.security;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Predicate;
import org.taskplan.server.admission.AdmissionHookDefinition;
import org.taskplan.server.core.ApiExceptions.ForbiddenException;
import org.taskplan.server.core.Event;
import org.taskplan.server.core.ListQuery;
import org.taskplan.server.core.Plans;
import org.taskplan.server.core.Resource;
import org.taskplan.server.core.ResourceStore;
import org.taskplan.server.core.TypeCatalog;
import org.taskplan.server.security.PermissionTable.Rule;
import tools.jackson.databind.JsonNode;

/**
 * Decides what a principal may do (PRD.md, Roles and role bindings): the permission table compiled from the {@code role} and
 * {@code role-binding} resources, and the break-glass principals that bypass it.
 *
 * <p>Enforcement points: every write (before admission, so a denied write runs no hook), every get, list and watch, and
 * the whoami endpoint. Security resources ({@link #SECURITY_TYPES}) need {@link Verb#MANAGE_SECURITY} on top of the write
 * verb. The special verbs are checked by {@link #check} like any other verb; their enforcement points are the privileged
 * fields and workspace binding hooks.
 *
 * <p>Requests with no principal are in-process calls made by the server itself, and are not checked. Every HTTP request
 * under {@code /api} has a principal, because the security chain authenticates it first.
 *
 * <p>The table is an informer on the store: a change to a role or role binding marks it stale, and the next decision
 * recompiles it from the store. Decisions made after the write's response is sent see the change.
 */
public final class Authorizer {

    /**
     * The user name of the bootstrap admin token, which is break-glass. It is reserved: no identity provider login may take
     * it (see {@link OidcAuthenticator}).
     */
    public static final String BREAK_GLASS_ADMIN = "admin";

    /** Types whose writes also need {@link Verb#MANAGE_SECURITY} (PRD.md, Special verbs). */
    public static final Set<String> SECURITY_TYPES = Set.of(
            PermissionTable.ROLE_TYPE,
            PermissionTable.ROLE_BINDING_TYPE,
            "service-account",
            "api-key",
            AdmissionHookDefinition.TYPE);

    private final ResourceStore store;
    private final Set<Principal> breakGlass;
    private final ResourceStore.Subscription subscription;
    /** Bumped on every role or binding event; a compiled table is current only for the generation it was built at. */
    private final AtomicLong generation = new AtomicLong();
    /** The last compiled table and the generation read before its compile started. Replaced, never mutated. */
    private volatile Compiled compiled = new Compiled(-1, PermissionTable.empty());

    /**
     * @param store the store holding the roles and bindings
     * @param breakGlass principals that are always allowed everything, whatever the bindings say: the configured admin
     */
    public Authorizer(ResourceStore store, Set<Principal> breakGlass) {
        this.store = store;
        this.breakGlass = Set.copyOf(breakGlass);
        // lost events may have changed a role or binding: recompile
        this.subscription =
                store.watch(store.currentRevision(), this::onEvent, compacted -> generation.incrementAndGet());
    }

    /** Stops following the store. */
    public void close() {
        subscription.close();
    }

    private void onEvent(Event event) {
        String type = event.key().type();
        if (PermissionTable.ROLE_TYPE.equals(type) || PermissionTable.ROLE_BINDING_TYPE.equals(type)) {
            generation.incrementAndGet();
        }
    }

    /**
     * The current table, recompiled first when a role or binding changed since it was compiled. A caller never sees a table
     * older than the last change it was notified of: the generation is read before the compile, so the compile sees at least
     * that change (the store applies a write before it publishes the event), and a later event makes the table stale again.
     * Concurrent callers wait for one compile instead of reading a table that is being rebuilt.
     */
    public PermissionTable table() {
        Compiled current = compiled;
        if (current.generation() == generation.get()) {
            return current.table();
        }
        synchronized (this) {
            long wanted = generation.get();
            current = compiled;
            if (current.generation() != wanted) {
                current = new Compiled(
                        wanted,
                        PermissionTable.compile(
                                listRootPlan(PermissionTable.ROLE_TYPE),
                                listRootPlan(PermissionTable.ROLE_BINDING_TYPE)));
                compiled = current;
            }
            return current.table();
        }
    }

    /** A compiled table and the generation it was built for. */
    private record Compiled(long generation, PermissionTable table) {}

    private List<org.taskplan.server.core.Resource> listRootPlan(String type) {
        return store.list(new ListQuery(type, Set.of(TypeCatalog.ROOT_PLAN), false, null, null, 0, null))
                .items();
    }

    /** Whether {@code principal} is a break-glass principal. */
    public boolean isBreakGlass(Principal principal) {
        return breakGlass.contains(principal);
    }

    /**
     * Whether {@code principal} may use {@code verb} on resources of {@code type}. A security type also needs
     * {@link Verb#MANAGE_SECURITY} for every other verb, reads included, so a wildcard read grant (the viewer role) does
     * not expose api keys or role bindings.
     */
    public boolean allows(Principal principal, String type, Verb verb) {
        TokenScope scope = principal.scope();
        if (scope != null) {
            // a constrained token is refused the plan type, which the constraints cannot pin to one plan
            if (scope.hasConstraints() && Plans.TYPE.equals(type)) {
                return false;
            }
            if (!grants(scope.rules(), type, verb)) {
                return false;
            }
        }
        // a scoped token is judged on the bindings of its subject too: the scope narrows them, never widens them
        Principal subject = principal.subject();
        if (isBreakGlass(subject)) {
            return true;
        }
        return grants(table().rulesFor(subject), type, verb);
    }

    /**
     * Whether one of {@code rules} grants {@code verb} on {@code type}. Writes and the security verb are checked here only
     * as the verb itself: for a security type, a read or a non-write also needs {@link Verb#MANAGE_SECURITY}, so a
     * wildcard read grant (the viewer role) does not expose api keys or role bindings.
     */
    private static boolean grants(List<Rule> rules, String type, Verb verb) {
        if (rules.stream().noneMatch(rule -> rule.grants(type, verb.wire()))) {
            return false;
        }
        // writes get the same check from checkWrite, after the write verb, so their denial names the verb first
        return verb.isWrite()
                || verb == Verb.MANAGE_SECURITY
                || !SECURITY_TYPES.contains(type)
                || rules.stream().anyMatch(rule -> rule.grants(type, Verb.MANAGE_SECURITY.wire()));
    }

    /** Whether {@code principal} may use {@code verb} on every type. */
    public boolean allowsAllTypes(Principal principal, Verb verb) {
        TokenScope scope = principal.scope();
        if (scope != null && (scope.hasConstraints() || !scope.grantsAllTypes(verb.wire()))) {
            return false;
        }
        Principal subject = principal.subject();
        return isBreakGlass(subject) || table().allowsAllTypes(subject, verb.wire());
    }

    /**
     * The roles through which {@code principal} holds {@code verb} on {@code type}, for rules that limit what a role may
     * write. Empty for a break-glass principal, whose rights come from no role.
     */
    public Set<String> rolesGranting(Principal principal, String type, Verb verb) {
        Principal subject = principal.subject();
        return isBreakGlass(subject) ? Set.of() : table().rolesGranting(subject, type, verb.wire());
    }

    /**
     * The rules in effect for a principal, for the whoami endpoint. A break-glass principal holds one rule with the
     * wildcard for types and verbs. A scoped token shows the rules of its scope; its subject's bindings narrow them further
     * at each decision.
     */
    public List<Rule> effectiveRules(Principal principal) {
        if (principal.scope() != null) {
            return principal.scope().rules();
        }
        if (isBreakGlass(principal)) {
            return List.of(new Rule(Set.of(Verb.WILDCARD), Set.of(Verb.WILDCARD)));
        }
        return table().rulesFor(principal);
    }

    /**
     * Checks a read or a write on one resource against the constraints of the current request's token. Does nothing for
     * a request whose principal is not scoped.
     *
     * @param id the id of the resource, or null for a create
     * @param body the body of the resource as stored or as sent
     * @param complete whether {@code body} is the whole resource (see {@link TokenScope#admits})
     * @throws ForbiddenException (403) when the token's constraints do not admit the resource
     */
    public void checkResource(String type, Verb verb, String plan, String id, JsonNode body, boolean complete) {
        Principal principal = Principals.current().orElse(null);
        if (principal == null || principal.scope() == null) {
            return;
        }
        if (!principal.scope().admits(type, plan, id, body, complete)) {
            throw new ForbiddenException("forbidden: the token of " + principal.id() + " may not " + verb.wire()
                    + " this " + type + " in " + plan);
        }
    }

    /**
     * Checks a list of {@code type} in {@code plan} for the current request. A token pinned to a task or a pool may not list
     * at all, since its constraints cannot filter the result; a token pinned to a plan lists only that plan.
     *
     * @throws ForbiddenException (403) when the verb or the constraints refuse the list
     */
    public void checkList(String type, String plan) {
        check(type, Verb.LIST);
        Principal principal = Principals.current().orElse(null);
        if (principal == null || principal.scope() == null) {
            return;
        }
        Map<String, String> constraints = principal.scope().constraints();
        if (constraints.containsKey(TokenScope.TASK) || constraints.containsKey(TokenScope.POOL)) {
            throw new ForbiddenException("forbidden: the token of " + principal.id()
                    + " is pinned to a task or pool and may" + " not list " + type);
        }
        if (constraints.containsKey(TokenScope.PLAN)
                && !constraints.get(TokenScope.PLAN).equals(plan)) {
            throw new ForbiddenException(
                    "forbidden: the token of " + principal.id() + " may not list " + type + " in " + plan);
        }
    }

    /**
     * Refuses a read across plans or types (such as the audit log) to a token that is pinned by any constraint, since its
     * constraints cannot filter the result.
     *
     * @throws ForbiddenException (403) when the current request's token is pinned
     */
    public void checkUnconstrained() {
        Principal principal = Principals.current().orElse(null);
        if (principal != null && principal.scope() != null && principal.scope().hasConstraints()) {
            throw new ForbiddenException("forbidden: the token of " + principal.id()
                    + " is pinned and may not read across" + " plans or types");
        }
    }

    /**
     * Checks a read or special verb for the principal of the current request.
     *
     * @throws ForbiddenException (403) when the principal lacks the verb on the type
     */
    public void check(String type, Verb verb) {
        check(Principals.current().orElse(null), type, verb);
    }

    /**
     * Checks a write for the principal of the current request: the write verb, and {@link Verb#MANAGE_SECURITY} for the
     * security types.
     *
     * @throws ForbiddenException (403) when either check fails
     */
    public void checkWrite(String type, Verb verb) {
        Principal principal = Principals.current().orElse(null);
        check(principal, type, verb);
        if (SECURITY_TYPES.contains(type)) {
            check(principal, type, Verb.MANAGE_SECURITY);
        }
    }

    /**
     * Checks a verb on every type, for a request that is not limited to one type.
     *
     * @throws ForbiddenException (403) when the principal has no wildcard-type grant for the verb
     */
    public void checkAllTypes(Verb verb) {
        Principal principal = Principals.current().orElse(null);
        if (principal != null && !allowsAllTypes(principal, verb)) {
            throw denied(principal, "*", verb);
        }
    }

    /**
     * The subset of {@code types} that {@code principal} may watch, in order. A null principal (in-process) may watch all.
     */
    public Set<String> watchable(Principal principal, Set<String> types) {
        if (principal == null) {
            return types;
        }
        return types.stream()
                .filter(type -> allows(principal, type, Verb.WATCH))
                .collect(java.util.stream.Collectors.toCollection(java.util.LinkedHashSet::new));
    }

    /** Checks {@code verb} on {@code type} for {@code principal}; a null principal is in-process and passes. */
    public void check(Principal principal, String type, Verb verb) {
        if (principal != null && !allows(principal, type, verb)) {
            throw denied(principal, type, verb);
        }
    }

    /**
     * The filter that drops the watch events of types {@code principal} may not watch (the {@link Verb#WATCH} verb). The
     * predicate is evaluated on the writing thread, so it takes the principal explicitly.
     */
    public Predicate<Event> watchAccess(Principal principal) {
        return event -> allows(principal, event.key().type(), Verb.WATCH) && admitsEvent(principal, event);
    }

    /** Whether the constraints of a scoped principal admit the object of a watch event (a scoped principal only). */
    private static boolean admitsEvent(Principal principal, Event event) {
        TokenScope scope = principal.scope();
        if (scope == null) {
            return true;
        }
        Resource object = event.object();
        return scope.admits(
                event.key().type(), event.key().plan(), event.key().id(), object == null ? null : object.body(), true);
    }

    private static ForbiddenException denied(Principal principal, String type, Verb verb) {
        return new ForbiddenException("forbidden: " + principal.id() + " may not " + verb.wire() + " " + type);
    }
}
