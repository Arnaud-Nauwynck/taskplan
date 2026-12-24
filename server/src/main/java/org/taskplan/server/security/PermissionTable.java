package org.taskplan.server.security;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.taskplan.server.core.Resource;
import tools.jackson.databind.JsonNode;

/**
 * The compiled form of the {@code role} and {@code role-binding} resources (PRD.md, Roles and role bindings): for each
 * principal, the rules of every role bound to it. Default deny: a principal is allowed a verb on a type only when one of
 * its rules names both, and allow rules are additive (there are no deny rules).
 *
 * <p>The table is immutable; {@link Authorizer} replaces it when the roles or bindings change. A role or binding that does
 * not parse grants nothing, and a binding to a missing role grants nothing.
 */
public final class PermissionTable {

    private static final Logger LOG = LoggerFactory.getLogger(PermissionTable.class);

    /** The type of role resources. */
    public static final String ROLE_TYPE = "role";

    /** The type of role-binding resources. */
    public static final String ROLE_BINDING_TYPE = "role-binding";

    /** One rule of a role: the verbs allowed on the listed types. Either list may hold the wildcard. */
    public record Rule(Set<String> types, Set<String> verbs) {

        public Rule {
            types = Set.copyOf(types);
            verbs = Set.copyOf(verbs);
        }

        /** Whether this rule grants {@code verb} on {@code type}. */
        public boolean grants(String type, String verb) {
            return (types.contains(Verb.WILDCARD) || types.contains(type))
                    && (verbs.contains(Verb.WILDCARD) || verbs.contains(verb));
        }
    }

    /**
     * A subject of a binding: {@code kind} is {@code user}, {@code group}, {@code service-account} or {@code system} (a
     * built-in operator; no credential authenticates as one).
     */
    record Subject(String kind, String name) {}

    /** A role-binding: the subjects it grants {@code roleRef} to. */
    record Binding(List<Subject> subjects, String roleRef) {}

    private static final PermissionTable EMPTY = new PermissionTable(Map.of(), List.of());

    private final Map<String, List<Rule>> rulesByRole;
    private final List<Binding> bindings;

    private PermissionTable(Map<String, List<Rule>> rulesByRole, List<Binding> bindings) {
        this.rulesByRole = rulesByRole;
        this.bindings = bindings;
    }

    /** A table that grants nothing. */
    public static PermissionTable empty() {
        return EMPTY;
    }

    /**
     * Compiles the role and role-binding resources (the ids are names within the root plan).
     *
     * @param roles the stored {@code role} resources
     * @param bindings the stored {@code role-binding} resources
     */
    public static PermissionTable compile(Collection<Resource> roles, Collection<Resource> bindings) {
        Map<String, List<Rule>> rules = new HashMap<>();
        for (Resource role : roles) {
            List<Rule> parsed = parseRules(role);
            if (parsed != null) {
                rules.put(role.id(), parsed);
            }
        }
        List<Binding> parsed = new ArrayList<>();
        for (Resource binding : bindings) {
            Binding b = parseBinding(binding);
            if (b != null) {
                parsed.add(b);
            }
        }
        return new PermissionTable(Map.copyOf(rules), List.copyOf(parsed));
    }

    /**
     * The rules of every role bound to {@code principal}, in binding order. A principal with a role restriction (see
     * {@link Principal#roles}) gets only the bound roles it lists, so a restriction never adds a right.
     */
    public List<Rule> rulesFor(Principal principal) {
        Objects.requireNonNull(principal, "principal");
        List<Rule> rules = new ArrayList<>();
        for (Binding binding : bindings) {
            boolean kept = principal.roles() == null || principal.roles().contains(binding.roleRef());
            if (kept && binding.subjects().stream().anyMatch(subject -> matches(subject, principal))) {
                rules.addAll(rulesByRole.getOrDefault(binding.roleRef(), List.of()));
            }
        }
        return List.copyOf(rules);
    }

    /** The ids of the roles bound to {@code principal} that grant {@code verb} on {@code type}. */
    public Set<String> rolesGranting(Principal principal, String type, String verb) {
        Set<String> roles = new HashSet<>();
        for (Binding binding : bindings) {
            boolean kept = principal.roles() == null || principal.roles().contains(binding.roleRef());
            if (kept
                    && binding.subjects().stream().anyMatch(subject -> matches(subject, principal))
                    && rulesByRole.getOrDefault(binding.roleRef(), List.of()).stream()
                            .anyMatch(rule -> rule.grants(type, verb))) {
                roles.add(binding.roleRef());
            }
        }
        return roles;
    }

    /** Whether {@code principal} may use {@code verb} on resources of {@code type}. */
    public boolean allows(Principal principal, String type, String verb) {
        return rulesFor(principal).stream().anyMatch(rule -> rule.grants(type, verb));
    }

    /** Whether {@code principal} may use {@code verb} on every type, which needs a rule with the wildcard type. */
    public boolean allowsAllTypes(Principal principal, String verb) {
        return rulesFor(principal).stream()
                .anyMatch(rule -> rule.types().contains(Verb.WILDCARD) && rule.grants(Verb.WILDCARD, verb));
    }

    private static boolean matches(Subject subject, Principal principal) {
        if (subject.kind().equals("group")) {
            return principal.groups().contains(subject.name());
        }
        return subject.kind().equals(principal.kind().prefix())
                && subject.name().equals(principal.name());
    }

    /** The rules of a role, or null when the role does not parse (it then grants nothing). */
    static List<Rule> parseRules(Resource role) {
        JsonNode rules = role.body().get("rules");
        if (rules == null || !rules.isArray()) {
            LOG.warn("role {} has no rules array; it grants nothing", role.id());
            return null;
        }
        List<Rule> parsed = new ArrayList<>();
        for (JsonNode rule : rules) {
            Set<String> types = strings(rule.get("types"));
            Set<String> verbs = strings(rule.get("verbs"));
            if (types == null || verbs == null || types.isEmpty() || verbs.isEmpty()) {
                LOG.warn("role {} has a malformed rule; it grants nothing", role.id());
                return null;
            }
            parsed.add(new Rule(types, verbs));
        }
        return List.copyOf(parsed);
    }

    private static Binding parseBinding(Resource binding) {
        JsonNode subjects = binding.body().get("subjects");
        JsonNode roleRef = binding.body().get("roleRef");
        if (subjects == null || !subjects.isArray() || roleRef == null || !roleRef.isString()) {
            LOG.warn("role-binding {} is malformed; it grants nothing", binding.id());
            return null;
        }
        List<Subject> parsed = new ArrayList<>();
        for (JsonNode subject : subjects) {
            JsonNode kind = subject.get("kind");
            JsonNode name = subject.get("name");
            if (kind == null || !kind.isString() || name == null || !name.isString()) {
                LOG.warn("role-binding {} has a malformed subject; it grants nothing", binding.id());
                return null;
            }
            parsed.add(new Subject(kind.stringValue(), name.stringValue()));
        }
        return new Binding(List.copyOf(parsed), roleRef.stringValue());
    }

    /** The strings of a JSON array, or null when the node is missing or not an array of strings. */
    private static Set<String> strings(JsonNode array) {
        if (array == null || !array.isArray()) {
            return null;
        }
        Set<String> values = new LinkedHashSet<>();
        for (JsonNode item : array) {
            if (!item.isString()) {
                return null;
            }
            values.add(item.stringValue());
        }
        return values;
    }
}
