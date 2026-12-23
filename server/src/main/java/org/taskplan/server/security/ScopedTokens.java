package org.taskplan.server.security;

import com.nimbusds.jwt.JWTClaimsSet;
import java.text.ParseException;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Date;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.UUID;
import org.taskplan.server.core.ApiException;
import org.taskplan.server.core.ApiExceptions.ForbiddenException;
import org.taskplan.server.core.ApiExceptions.InvalidException;
import org.taskplan.server.core.Resource;
import org.taskplan.server.core.ResourceKey;
import org.taskplan.server.core.ResourceStore;
import org.taskplan.server.core.TypeCatalog;
import org.taskplan.server.security.PermissionTable.Rule;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * Scoped tokens (PRD-technical.md, Security; PRD.md, API keys and Runners): a principal asks the server for a JWT that
 * carries a narrower set of rules and optional constraints (plan, task, pool) and a shorter life than its own.
 *
 * <p>Issuing is bounded by the issuer. Every requested rule must be granted to the issuer by the authorizer, so the token
 * cannot exceed the issuer's rights; the constraints of the issuer are kept, so a token cannot drop them; its expiry is
 * capped at the issuer's own. Verification checks the signature against the server keys ({@link TokenSigner}), the issuer,
 * the expiry, and that a service account the token names still exists. The rights a token uses are the intersection of its
 * scope and the current bindings of its subject, see {@link Authorizer#allows}.
 *
 * <p>The claims are {@code iss} ({@link #ISSUER}), {@code sub} (the subject's principal string, such as {@code
 * service-account:ci}), {@code jti}, {@code iat}, {@code exp}, {@code groups} (the subject's groups), {@code keyRoles} (the
 * role restriction of the issuing API key, only when it has one), and the JSON strings {@code rules} and {@code
 * constraints}.
 */
public final class ScopedTokens {

    /** The {@code iss} claim of every token the server signs. */
    public static final String ISSUER = "taskplan";

    /**
     * Request attribute holding the {@link Instant} at which the credential of the request ends, set only when it has an end.
     * A token issued for the request may not outlive it.
     */
    public static final String CALLER_EXPIRES_ATTRIBUTE = "taskplan.security.callerExpires";

    /** The lifetime of a token that does not ask for one. */
    static final long DEFAULT_TTL_SECONDS = 900;

    /** The longest lifetime a token may ask for. */
    static final long MAX_TTL_SECONDS = 86_400;

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final String RULES_CLAIM = "rules";
    private static final String CONSTRAINTS_CLAIM = "constraints";
    private static final String GROUPS_CLAIM = "groups";
    private static final String KEY_ROLES_CLAIM = "keyRoles";

    /**
     * A token request as the client sent it.
     *
     * @param expiresInSeconds the lifetime asked for, or null for the default
     * @param rules rules asked for directly; empty when none
     * @param roles names of roles whose rules are asked for; empty when none
     * @param constraints the constraints asked for (keys from {@link TokenScope#CONSTRAINT_KEYS})
     */
    public record Request(
            Long expiresInSeconds, List<Rule> rules, List<String> roles, Map<String, String> constraints) {}

    /** A token that was issued: its compact form, its id ({@code jti}) and its expiry. */
    public record Issued(String token, String tokenId, Instant expires) {}

    private final TokenSigner signer;
    private final ResourceStore store;
    private final Authorizer authorizer;
    private final Clock clock;

    public ScopedTokens(TokenSigner signer, ResourceStore store, Authorizer authorizer, Clock clock) {
        this.signer = signer;
        this.store = store;
        this.authorizer = authorizer;
        this.clock = clock;
    }

    /**
     * Parses the body of a token request.
     *
     * @throws InvalidException when the body is not an object of the documented shape
     */
    public static Request parseRequest(JsonNode body) {
        if (body == null || !body.isObject()) {
            throw new InvalidException("the token request must be a JSON object");
        }
        Long expiresInSeconds = null;
        JsonNode lifetime = body.get("expiresInSeconds");
        if (lifetime != null) {
            if (!lifetime.isNumber()) {
                throw new InvalidException("expiresInSeconds must be a number of seconds");
            }
            expiresInSeconds = lifetime.asLong();
        }
        List<Rule> rules = new ArrayList<>();
        JsonNode rulesNode = body.get("rules");
        if (rulesNode != null) {
            if (!rulesNode.isArray()) {
                throw new InvalidException("rules must be an array of {types, verbs}");
            }
            for (JsonNode rule : rulesNode) {
                rules.add(parseRule(rule));
            }
        }
        List<String> roles = new ArrayList<>();
        JsonNode rolesNode = body.get("roles");
        if (rolesNode != null) {
            roles.addAll(strings(rolesNode, "roles"));
        }
        Map<String, String> constraints = new TreeMap<>();
        JsonNode constraintsNode = body.get("constraints");
        if (constraintsNode != null) {
            if (!constraintsNode.isObject()) {
                throw new InvalidException("constraints must be an object of plan, task and pool");
            }
            for (String key : constraintsNode.propertyNames()) {
                JsonNode value = constraintsNode.get(key);
                if (!TokenScope.CONSTRAINT_KEYS.contains(key)) {
                    throw new InvalidException("unknown constraint '" + key + "'; use plan, task or pool");
                }
                if (value == null || !value.isString() || value.stringValue().isBlank()) {
                    throw new InvalidException("constraint '" + key + "' must be a non-empty string");
                }
                constraints.put(key, value.stringValue());
            }
        }
        return new Request(expiresInSeconds, rules, roles, constraints);
    }

    /**
     * Issues a token for {@code caller}.
     *
     * @param caller the authenticated principal asking for the token, as the request authenticated it
     * @param callerExpires when the credential of the caller ends, or null when it has no end
     * @throws InvalidException when the request is malformed, names an unknown role, or asks for a lifetime out of range
     * @throws ForbiddenException when a requested rule is beyond the caller's rights, a constraint would change the caller's,
     *     or the caller's credential has ended
     */
    public Issued issue(Principal caller, Instant callerExpires, Request request) {
        List<Rule> rules = requestedRules(caller, request);
        checkWithin(caller, rules);
        Map<String, String> constraints = mergeConstraints(caller, request.constraints());
        Instant now = clock.instant().truncatedTo(ChronoUnit.SECONDS);
        Instant expires = expiry(now, callerExpires, request.expiresInSeconds());
        Principal subject = caller.subject();
        String tokenId = UUID.randomUUID().toString();
        JWTClaimsSet.Builder claims = new JWTClaimsSet.Builder()
                .issuer(ISSUER)
                .subject(subject.id())
                .jwtID(tokenId)
                .issueTime(Date.from(now))
                .expirationTime(Date.from(expires))
                .claim(GROUPS_CLAIM, new ArrayList<>(new TreeSet<>(subject.groups())))
                .claim(RULES_CLAIM, rulesJson(rules))
                .claim(CONSTRAINTS_CLAIM, constraintsJson(constraints));
        if (subject.roles() != null) {
            claims.claim(KEY_ROLES_CLAIM, new ArrayList<>(new TreeSet<>(subject.roles())));
        }
        return new Issued(signer.sign(claims.build()), tokenId, expires);
    }

    /** The public keys the server signs tokens with, as the JWKS document served at {@code /api/v1/jwks.json}. */
    public String publicJwks() {
        return signer.publicJwks();
    }

    /**
     * The principal and expiry of a presented scoped token, or empty when the token is not one of ours, is forged, has
     * expired, names an unknown subject, or does not parse.
     */
    public Optional<Credential> resolve(String token) {
        Optional<JWTClaimsSet> claims = signer.verify(token);
        if (claims.isEmpty()) {
            return Optional.empty();
        }
        try {
            return fromClaims(claims.get(), clock.instant());
        } catch (ParseException | JacksonException | IllegalArgumentException | ApiException e) {
            return Optional.empty();
        }
    }

    private Optional<Credential> fromClaims(JWTClaimsSet claims, Instant now) throws ParseException {
        Date expiry = claims.getExpirationTime();
        if (!ISSUER.equals(claims.getIssuer())
                || expiry == null
                || !expiry.toInstant().isAfter(now)) {
            return Optional.empty();
        }
        String tokenId = claims.getJWTID();
        String subject = claims.getSubject();
        if (tokenId == null || tokenId.isBlank() || subject == null) {
            return Optional.empty();
        }
        int colon = subject.indexOf(':');
        if (colon <= 0 || colon == subject.length() - 1) {
            return Optional.empty();
        }
        String kind = subject.substring(0, colon);
        String name = subject.substring(colon + 1);
        Principal.PrincipalKind principalKind = switch (kind) {
            case "user" -> Principal.PrincipalKind.USER;
            case "service-account" -> Principal.PrincipalKind.SERVICE_ACCOUNT;
            default -> null;
        };
        if (principalKind == null) {
            return Optional.empty();
        }
        if (principalKind == Principal.PrincipalKind.SERVICE_ACCOUNT
                && store.get(new ResourceKey(ApiKeys.SERVICE_ACCOUNT_TYPE, TypeCatalog.ROOT_PLAN, name))
                        .isEmpty()) {
            return Optional.empty();
        }
        List<String> groupList = claims.getStringListClaim(GROUPS_CLAIM);
        Set<String> groups = groupList == null ? Set.of() : Set.copyOf(groupList);
        List<Rule> rules = parseRulesJson(claims.getStringClaim(RULES_CLAIM));
        Map<String, String> constraints = parseConstraintsJson(claims.getStringClaim(CONSTRAINTS_CLAIM));
        List<String> keyRoles = claims.getStringListClaim(KEY_ROLES_CLAIM);
        Principal principal = new Principal(
                principalKind,
                name,
                groups,
                new TokenScope(tokenId, rules, constraints),
                keyRoles == null ? null : Set.copyOf(keyRoles));
        return Optional.of(new Credential(principal, expiry.toInstant()));
    }

    /** The rules asked for, from the roles and the rules of the request; the caller's own rules when none are asked for. */
    private List<Rule> requestedRules(Principal caller, Request request) {
        List<Rule> rules = new ArrayList<>(request.rules());
        for (String role : request.roles()) {
            Resource stored = store.get(new ResourceKey(PermissionTable.ROLE_TYPE, TypeCatalog.ROOT_PLAN, role))
                    .orElseThrow(() -> new InvalidException("role '" + role + "' does not exist"));
            List<Rule> parsed = PermissionTable.parseRules(stored);
            if (parsed == null) {
                throw new InvalidException("role '" + role + "' is malformed");
            }
            rules.addAll(parsed);
        }
        if (rules.isEmpty()) {
            rules.addAll(authorizer.effectiveRules(caller));
        }
        return rules;
    }

    /**
     * Every verb and type of the requested rules must be granted to the caller, expanding the wildcards: a wildcard type needs
     * the verb on every type, a wildcard verb needs every verb.
     */
    private void checkWithin(Principal caller, List<Rule> requested) {
        for (Rule rule : requested) {
            for (String type : rule.types()) {
                for (String wire : expandVerbs(rule.verbs())) {
                    Verb verb = Verb.fromWire(wire)
                            .orElseThrow(() -> new InvalidException("unknown verb '" + wire + "' in a rule"));
                    boolean granted = Verb.WILDCARD.equals(type)
                            ? authorizer.allowsAllTypes(caller, verb)
                            : authorizer.allows(caller, type, verb);
                    if (!granted) {
                        throw new ForbiddenException("token request exceeds the rights of " + caller.id() + ": may not "
                                + wire + " " + type);
                    }
                }
            }
        }
    }

    private static Set<String> expandVerbs(Set<String> verbs) {
        if (!verbs.contains(Verb.WILDCARD)) {
            return verbs;
        }
        Set<String> all = new LinkedHashSet<>();
        for (Verb verb : Verb.values()) {
            all.add(verb.wire());
        }
        return all;
    }

    /** The constraints of the caller, kept, plus the requested ones; a requested value may not change a kept one. */
    private static Map<String, String> mergeConstraints(Principal caller, Map<String, String> requested) {
        Map<String, String> merged = new TreeMap<>();
        if (caller.scope() != null) {
            merged.putAll(caller.scope().constraints());
        }
        for (Map.Entry<String, String> entry : requested.entrySet()) {
            String kept = merged.get(entry.getKey());
            if (kept != null && !kept.equals(entry.getValue())) {
                throw new ForbiddenException("constraint '" + entry.getKey() + "' of the caller is '" + kept
                        + "'; a token may not change it");
            }
            merged.put(entry.getKey(), entry.getValue());
        }
        return merged;
    }

    /** The expiry: the lifetime asked for (or the default), capped at the caller's own credential end. */
    private static Instant expiry(Instant now, Instant callerExpires, Long requested) {
        long ttl = requested == null ? DEFAULT_TTL_SECONDS : requested;
        if (ttl <= 0 || ttl > MAX_TTL_SECONDS) {
            throw new InvalidException("expiresInSeconds must be between 1 and " + MAX_TTL_SECONDS);
        }
        if (callerExpires != null && !callerExpires.isAfter(now)) {
            throw new ForbiddenException("the credential of the caller has ended");
        }
        Instant expires = now.plusSeconds(ttl);
        if (callerExpires != null && expires.isAfter(callerExpires)) {
            expires = callerExpires.truncatedTo(ChronoUnit.SECONDS);
        }
        if (!expires.isAfter(now)) {
            throw new ForbiddenException("the credential of the caller ends too soon for a token");
        }
        return expires;
    }

    private static Rule parseRule(JsonNode node) {
        if (node == null || !node.isObject()) {
            throw new InvalidException("each rule must be an object of types and verbs");
        }
        Set<String> types = Set.copyOf(strings(node.get("types"), "rule types"));
        Set<String> verbs = Set.copyOf(strings(node.get("verbs"), "rule verbs"));
        for (String verb : verbs) {
            if (!Verb.isKnown(verb)) {
                throw new InvalidException("unknown verb '" + verb + "' in a rule");
            }
        }
        return new Rule(types, verbs);
    }

    private static List<String> strings(JsonNode array, String what) {
        if (array == null || !array.isArray() || array.size() == 0) {
            throw new InvalidException(what + " must be a non-empty array of strings");
        }
        List<String> values = new ArrayList<>();
        for (JsonNode item : array) {
            if (!item.isString() || item.stringValue().isBlank()) {
                throw new InvalidException(what + " must be a non-empty array of strings");
            }
            values.add(item.stringValue());
        }
        return values;
    }

    private static String rulesJson(List<Rule> rules) {
        ArrayNode array = JSON.createArrayNode();
        for (Rule rule : rules) {
            ObjectNode node = array.addObject();
            ArrayNode types = node.putArray("types");
            new TreeSet<>(rule.types()).forEach(types::add);
            ArrayNode verbs = node.putArray("verbs");
            new TreeSet<>(rule.verbs()).forEach(verbs::add);
        }
        return JSON.writeValueAsString(array);
    }

    private static String constraintsJson(Map<String, String> constraints) {
        ObjectNode node = JSON.createObjectNode();
        for (Map.Entry<String, String> entry : constraints.entrySet()) {
            node.put(entry.getKey(), entry.getValue());
        }
        return JSON.writeValueAsString(node);
    }

    private static List<Rule> parseRulesJson(String text) {
        if (text == null) {
            return List.of();
        }
        JsonNode array = JSON.readTree(text);
        List<Rule> rules = new ArrayList<>();
        for (JsonNode node : array) {
            rules.add(parseRule(node));
        }
        return rules;
    }

    private static Map<String, String> parseConstraintsJson(String text) {
        if (text == null) {
            return Map.of();
        }
        JsonNode object = JSON.readTree(text);
        Map<String, String> constraints = new TreeMap<>();
        for (String key : object.propertyNames()) {
            if (!TokenScope.CONSTRAINT_KEYS.contains(key)) {
                throw new IllegalArgumentException("unknown constraint " + key);
            }
            constraints.put(key, object.get(key).stringValue());
        }
        return constraints;
    }
}
