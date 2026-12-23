package org.taskplan.server.core;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Optional;

/**
 * Remembers the first result of a create that carried an {@code Idempotency-Key} (PRD-technical.md, Ids), so a retry after
 * a network failure returns that result instead of creating a duplicate. Records are scoped by principal and expire after
 * a fixed TTL (24 hours by default).
 *
 * <p>Records live in memory: they are lost on restart. A durable record type can replace this class later without changing
 * the controller contract.
 *
 * <p>Callers that check then create must hold the cache's monitor across both steps, so two concurrent requests with the
 * same key cannot both create. The controller does this.
 */
public final class IdempotencyCache {

    /** How long a key is remembered after its first use. */
    public static final Duration DEFAULT_TTL = Duration.ofHours(24);

    /** Longest accepted key, in characters. */
    public static final int MAX_KEY_LENGTH = 255;

    /**
     * A remembered create.
     *
     * @param fingerprint digest of the plan, type and body of the first request
     * @param resource the resource the first request created, as it was returned
     */
    public record Entry(String fingerprint, Resource resource) {}

    private record Stored(Instant recordedAt, Entry entry) {}

    private final Clock clock;
    private final Duration ttl;
    /** Insertion order is recording order, so expired records sit at the head. */
    private final LinkedHashMap<String, Stored> entries = new LinkedHashMap<>();

    public IdempotencyCache(Clock clock, Duration ttl) {
        this.clock = clock;
        this.ttl = ttl;
    }

    /** The remembered create for this principal and key, or empty when absent or expired. */
    public synchronized Optional<Entry> find(String principal, String key) {
        Instant now = clock.instant();
        purgeExpired(now);
        Stored stored = entries.get(scoped(principal, key));
        return stored == null ? Optional.empty() : Optional.of(stored.entry());
    }

    /** Remembers the result of a create under this principal and key, replacing any expired record. */
    public synchronized void record(String principal, String key, String fingerprint, Resource resource) {
        Instant now = clock.instant();
        purgeExpired(now);
        String scoped = scoped(principal, key);
        entries.remove(scoped);
        entries.put(scoped, new Stored(now, new Entry(fingerprint, resource)));
    }

    /** Digest identifying a create request: its plan, type and canonical body. */
    public static String fingerprint(String plan, String type, String canonicalBody) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            String material = plan + "\n" + type + "\n" + canonicalBody;
            return HexFormat.of().formatHex(digest.digest(material.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is required by every Java runtime", e);
        }
    }

    private void purgeExpired(Instant now) {
        Iterator<Stored> oldestFirst = entries.values().iterator();
        while (oldestFirst.hasNext()) {
            if (oldestFirst.next().recordedAt().plus(ttl).isAfter(now)) {
                return;
            }
            oldestFirst.remove();
        }
    }

    private static String scoped(String principal, String key) {
        return principal + "\n" + key;
    }
}
