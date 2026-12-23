package org.taskplan.server.security;

import java.io.IOException;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.taskplan.server.core.ApiException;
import org.taskplan.server.core.ApiExceptions;
import org.taskplan.server.core.ListQuery;
import org.taskplan.server.core.ListResult;
import org.taskplan.server.core.Resource;
import org.taskplan.server.core.ResourceKey;
import org.taskplan.server.core.ResourceStore;
import org.taskplan.server.core.Selectors;
import org.taskplan.server.core.SharedSecrets;
import org.taskplan.server.core.TypeCatalog;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * API keys of service accounts (PRD.md, Identity; PRD-technical.md, Authentication). An {@code api-key} resource in the root
 * plan belongs to a {@code service-account}. Its secret, {@code tp_} followed by 256 random bits in base62, is returned once
 * in the create response; the server keeps only a salted hash of it, in the {@code secretHash} field, and the first
 * characters in {@code prefix} to find the key again.
 *
 * <p>The hash is SHA-256 over a server pepper and the secret, compared in constant time. The pepper is generated on the first
 * start and kept in the file given at construction, next to the bootstrap token hash. Instances sharing a database keep it
 * there instead, unless that file is provided as configuration.
 *
 * <p>Server-managed fields ({@code prefix}, {@code secretHash}, {@code lastUsedTime}) are never taken from a client:
 * {@link #issue}, {@link #keepServerFields} and {@link #checkPatch} enforce that for each write verb. {@link #redact} removes
 * {@code secretHash} from every response that carries a key.
 *
 * <p>A key may list {@code roles}: its rights are then those of its service account's bindings of these roles only (see
 * {@link Principal#roles}).
 */
public final class ApiKeys {

    /** Name of the resource type of API keys. */
    public static final String TYPE = "api-key";

    /** Name of the resource type of service accounts. */
    public static final String SERVICE_ACCOUNT_TYPE = "service-account";

    /** Fields the server sets on an api-key. A client may read them but never write them. */
    static final String PREFIX_FIELD = "prefix";

    static final String SECRET_HASH_FIELD = "secretHash";
    static final String LAST_USED_FIELD = "lastUsedTime";

    /** The optional field listing the roles a key is restricted to. */
    static final String ROLES_FIELD = "roles";

    /** Where the pepper of the secret hashes is kept, under the data directory. */
    public static final String PEPPER_FILE = "security/api-key-pepper";

    /** Name of the shared pepper. */
    static final String SHARED_PEPPER = "api-key-pepper";

    /** Length of the stored prefix: the {@code tp_} marker and the first eight characters of the random part. */
    static final int PREFIX_LENGTH = BootstrapAdminToken.PREFIX.length() + 8;

    /** Random bytes of a secret. 256 bits, so 43 base62 digits are enough to hold all of them. */
    static final int SECRET_BYTES = 32;

    private static final int SECRET_DIGITS = 43;
    private static final String BASE62 = "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz";
    private static final Duration TOUCH_INTERVAL = Duration.ofMinutes(1);
    private static final Logger LOG = LoggerFactory.getLogger(ApiKeys.class);
    private static final SecureRandom RANDOM = new SecureRandom();

    private final ResourceStore store;
    private final Clock clock;
    private final byte[] pepper;
    private final Map<String, Instant> lastTouched = new ConcurrentHashMap<>();
    private final ExecutorService touches =
            Executors.newSingleThreadExecutor(Thread.ofVirtual().factory());

    private ApiKeys(ResourceStore store, Clock clock, byte[] pepper) {
        this.store = store;
        this.clock = clock;
        this.pepper = pepper;
    }

    /**
     * Opens the key service, creating the pepper file on the first start.
     *
     * @param pepperFile file holding the pepper, hex encoded
     */
    public static ApiKeys open(ResourceStore store, Clock clock, Path pepperFile) throws IOException {
        byte[] pepper;
        if (Files.exists(pepperFile)) {
            pepper = readPepper(pepperFile);
        } else {
            pepper = newPepper();
            Path parent = pepperFile.toAbsolutePath().getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            Files.writeString(pepperFile, HexFormat.of().formatHex(pepper) + "\n", StandardCharsets.US_ASCII);
        }
        return new ApiKeys(store, clock, pepper);
    }

    /**
     * Opens the key service of instances sharing a database. A pepper file, when present, is configuration and is used as
     * is; otherwise the pepper is the shared one, generated by the first instance.
     */
    public static ApiKeys open(ResourceStore store, Clock clock, Path pepperFile, SharedSecrets secrets)
            throws IOException {
        byte[] pepper = Files.exists(pepperFile)
                ? readPepper(pepperFile)
                : HexFormat.of()
                        .parseHex(secrets.putIfAbsent(
                                SHARED_PEPPER, HexFormat.of().formatHex(newPepper())));
        return new ApiKeys(store, clock, pepper);
    }

    private static byte[] readPepper(Path file) throws IOException {
        return HexFormat.of()
                .parseHex(Files.readString(file, StandardCharsets.US_ASCII).strip());
    }

    private static byte[] newPepper() {
        byte[] pepper = new byte[SECRET_BYTES];
        RANDOM.nextBytes(pepper);
        return pepper;
    }

    /** Whether a bearer token has the shape of an API key, so the key lookup should be tried. */
    public static boolean looksLikeKey(String token) {
        return token.startsWith(BootstrapAdminToken.PREFIX) && token.length() > PREFIX_LENGTH;
    }

    /**
     * Generates a new secret for a create body and sets {@code prefix} and {@code secretHash} in it. Any values the client
     * sent for them are replaced.
     *
     * @return the secret, to be shown to the caller once
     */
    public String issue(ObjectNode body) {
        String secret = newSecret();
        body.put(PREFIX_FIELD, prefixOf(secret));
        body.put(SECRET_HASH_FIELD, hash(secret));
        body.remove(LAST_USED_FIELD);
        return secret;
    }

    /**
     * Copies the server-managed fields of the stored key into a replace body, whatever the client sent for them.
     */
    public static void keepServerFields(Resource current, ObjectNode body) {
        for (String field : List.of(PREFIX_FIELD, SECRET_HASH_FIELD, LAST_USED_FIELD)) {
            if (current.body().has(field)) {
                body.set(field, current.body().get(field));
            } else {
                body.remove(field);
            }
        }
    }

    /**
     * Rejects a merge patch that names a server-managed field.
     *
     * @throws ApiExceptions.InvalidException when the patch sets {@code prefix}, {@code secretHash} or {@code lastUsedTime}
     */
    public static void checkPatch(ObjectNode patch) {
        for (String field : List.of(PREFIX_FIELD, SECRET_HASH_FIELD, LAST_USED_FIELD)) {
            if (patch.has(field)) {
                throw new ApiExceptions.InvalidException("field '" + field + "' of an api-key is set by the server");
            }
        }
    }

    /**
     * Checks the admitted state of an api-key: its service account and every role it lists must exist. A caller restricted
     * to some roles may only write keys restricted to a subset of them, so that it cannot lift its own restriction.
     *
     * @throws ApiExceptions.InvalidException when the service account or a role does not exist
     * @throws ApiExceptions.ForbiddenException when the key would be less restricted than the caller
     */
    public void validate(Resource candidate) {
        Set<String> allowed = Principals.current().map(Principal::roles).orElse(null);
        if (allowed != null) {
            Set<String> wanted = rolesOf(candidate);
            if (wanted == null || !allowed.containsAll(wanted)) {
                throw new ApiExceptions.ForbiddenException(
                        "forbidden: a credential restricted to roles may only write api-keys restricted to a subset of"
                                + " them");
            }
        }
        for (String role : Optional.ofNullable(rolesOf(candidate)).orElse(Set.of())) {
            if (store.get(new ResourceKey(PermissionTable.ROLE_TYPE, TypeCatalog.ROOT_PLAN, role))
                    .isEmpty()) {
                throw new ApiExceptions.InvalidException("role '" + role + "' does not exist");
            }
        }
        if (!candidate.body().has("serviceAccount")) {
            return;
        }
        String account = candidate.body().get("serviceAccount").stringValue();
        if (store.get(serviceAccountKey(account)).isEmpty()) {
            throw new ApiExceptions.InvalidException("service-account '" + account + "' does not exist");
        }
    }

    /**
     * The response form of a resource: an api-key without its {@code secretHash}, anything else unchanged. Use it on every
     * response that carries a stored resource.
     */
    public static Resource redact(Resource resource) {
        if (!TYPE.equals(resource.type()) || !resource.body().has(SECRET_HASH_FIELD)) {
            return resource;
        }
        ObjectNode body = resource.body().deepCopy();
        body.remove(SECRET_HASH_FIELD);
        return new Resource(
                resource.type(),
                resource.plan(),
                resource.id(),
                resource.version(),
                resource.createdTime(),
                resource.updatedTime(),
                resource.createdBy(),
                resource.updatedBy(),
                resource.labels(),
                resource.expireTime(),
                body);
    }

    /**
     * The principal of a presented API key, or empty when the token is no live key: unknown, wrong, expired, revoked by
     * deleting the key, or belonging to a deleted service account. A successful match records the key's last use
     * asynchronously.
     */
    public Optional<Principal> authenticate(String token) {
        return resolve(token).map(Credential::principal);
    }

    /** As {@link #authenticate}, also giving when the key expires, so a token issued with it may not outlive it. */
    public Optional<Credential> resolve(String token) {
        if (!looksLikeKey(token)) {
            return Optional.empty();
        }
        ListResult candidates = store.list(new ListQuery(
                TYPE,
                null,
                false,
                null,
                Selectors.FieldSelector.parse(PREFIX_FIELD + "=" + prefixOf(token)),
                List.of(),
                0,
                null));
        String presentedHash = hash(token);
        Instant now = clock.instant();
        for (Resource key : candidates.items()) {
            if (!matchesHash(key, presentedHash)) {
                continue;
            }
            if (key.isExpired(now)) {
                return Optional.empty();
            }
            if (!key.body().has("serviceAccount")) {
                return Optional.empty();
            }
            String account = key.body().get("serviceAccount").stringValue();
            if (store.get(serviceAccountKey(account)).isEmpty()) {
                return Optional.empty();
            }
            touch(key.id(), now);
            Principal principal =
                    new Principal(Principal.PrincipalKind.SERVICE_ACCOUNT, account, Set.of(), null, rolesOf(key));
            return Optional.of(new Credential(principal, key.expireTime()));
        }
        return Optional.empty();
    }

    /**
     * The role restriction of a key, or null when it has none. A {@code roles} member that is not an array of strings
     * fails closed: what cannot be read grants nothing.
     */
    private static Set<String> rolesOf(Resource key) {
        JsonNode roles = key.body().get(ROLES_FIELD);
        if (roles == null) {
            return null;
        }
        Set<String> names = new LinkedHashSet<>();
        if (roles.isArray()) {
            for (JsonNode role : roles) {
                if (role.isString()) {
                    names.add(role.stringValue());
                }
            }
        }
        return names;
    }

    /** Stops the background writer of {@code lastUsedTime}. Pending updates are dropped. */
    public void close() {
        touches.shutdownNow();
    }

    private void touch(String id, Instant now) {
        Instant last = lastTouched.get(id);
        if (last != null && now.isBefore(last.plus(TOUCH_INTERVAL))) {
            return;
        }
        lastTouched.put(id, now);
        try {
            touches.execute(() -> recordLastUsed(id, now));
        } catch (java.util.concurrent.RejectedExecutionException e) {
            LOG.debug("lastUsedTime of api-key '{}' not recorded: the service is closing", id);
        }
    }

    private void recordLastUsed(String id, Instant now) {
        ResourceKey key = new ResourceKey(TYPE, TypeCatalog.ROOT_PLAN, id);
        try {
            store.get(key).ifPresent(current -> {
                ObjectNode body = current.body().deepCopy();
                body.put(LAST_USED_FIELD, now.toString());
                store.update(
                        new Resource(
                                current.type(),
                                current.plan(),
                                current.id(),
                                current.version(),
                                current.createdTime(),
                                now,
                                current.createdBy(),
                                current.updatedBy(),
                                current.labels(),
                                current.expireTime(),
                                body),
                        current.version());
            });
        } catch (ApiException | IllegalStateException e) {
            // The key was changed or deleted meanwhile; the next use records the time again.
            LOG.debug("lastUsedTime of api-key '{}' not recorded: {}", id, e.getMessage());
        }
    }

    private boolean matchesHash(Resource key, String presentedHash) {
        if (!key.body().has(SECRET_HASH_FIELD)) {
            return false;
        }
        return MessageDigest.isEqual(
                key.body().get(SECRET_HASH_FIELD).stringValue().getBytes(StandardCharsets.US_ASCII),
                presentedHash.getBytes(StandardCharsets.US_ASCII));
    }

    private String hash(String secret) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            digest.update(pepper);
            digest.update(secret.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is not available", e);
        }
    }

    private static ResourceKey serviceAccountKey(String account) {
        return new ResourceKey(SERVICE_ACCOUNT_TYPE, TypeCatalog.ROOT_PLAN, account);
    }

    static String prefixOf(String secret) {
        return secret.substring(0, Math.min(PREFIX_LENGTH, secret.length()));
    }

    /** A new secret: the {@code tp_} marker and 256 random bits in base62. */
    static String newSecret() {
        byte[] random = new byte[SECRET_BYTES];
        RANDOM.nextBytes(random);
        return BootstrapAdminToken.PREFIX + toBase62(new BigInteger(1, random));
    }

    static String toBase62(BigInteger value) {
        StringBuilder digits = new StringBuilder();
        BigInteger rest = value;
        BigInteger base = BigInteger.valueOf(62);
        while (rest.signum() > 0) {
            BigInteger[] quotientAndRemainder = rest.divideAndRemainder(base);
            digits.append(BASE62.charAt(quotientAndRemainder[1].intValue()));
            rest = quotientAndRemainder[0];
        }
        while (digits.length() < SECRET_DIGITS) {
            digits.append(BASE62.charAt(0));
        }
        return digits.reverse().toString();
    }
}
