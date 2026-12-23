package org.taskplan.server.core;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.locks.ReentrantLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * Remembers the first result of a create that carried an {@code Idempotency-Key} (PRD-technical.md, Ids), so a retry after
 * a network failure returns that result instead of creating a duplicate. Records are scoped by principal and expire after
 * a fixed TTL (24 hours by default).
 *
 * <p>With a backing file the records survive a restart: each record is appended to the file as one JSON line when it is
 * recorded, the file is loaded (expired lines dropped) when the cache is opened, and it is rewritten atomically whenever
 * expired records are purged. Without a file the records live in memory only.
 *
 * <p>A {@linkplain #reserve reservation} holds one lock of the cache until it is closed, so two concurrent requests with the
 * same key cannot both create.
 */
public final class IdempotencyCache implements IdempotencyRecords {

    private static final Logger LOG = LoggerFactory.getLogger(IdempotencyCache.class);

    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    /** Name of the backing file inside the data dir. */
    public static final String FILE_NAME = "idempotency.jsonl";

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

    private record Stored(Instant recordedAt, String principal, String key, Entry entry) {}

    private final Clock clock;
    private final Duration ttl;
    /** Backing file of the records, or null when they live in memory only. */
    private final Path file;
    /** Insertion order is recording order, so expired records sit at the head. */
    private final LinkedHashMap<String, Stored> entries = new LinkedHashMap<>();

    private final ReentrantLock reservations = new ReentrantLock();

    /** An in-memory cache: records are lost on restart. */
    public IdempotencyCache(Clock clock, Duration ttl) {
        this(clock, ttl, null);
    }

    /**
     * A cache backed by {@code file} (created on the first record when absent). Records found in the file are loaded unless
     * they have expired; a line that cannot be read is dropped, as a crash can leave one half-written at the end.
     *
     * @param file the backing file, or null for an in-memory cache
     */
    public IdempotencyCache(Clock clock, Duration ttl, Path file) {
        this.clock = clock;
        this.ttl = ttl;
        this.file = file;
        if (file != null) {
            load();
        }
    }

    @Override
    public Reservation reserve(String principal, String key) {
        reservations.lock();
        boolean reserved = false;
        try {
            Optional<Entry> first = find(principal, key);
            reserved = true;
            return new Reservation() {
                @Override
                public Optional<Entry> first() {
                    return first;
                }

                @Override
                public void record(String fingerprint, Resource resource) {
                    IdempotencyCache.this.record(principal, key, fingerprint, resource);
                }

                @Override
                public void close() {
                    reservations.unlock();
                }
            };
        } finally {
            if (!reserved) {
                reservations.unlock();
            }
        }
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
        Stored stored = new Stored(now, principal, key, new Entry(fingerprint, resource));
        entries.put(scoped, stored);
        if (file != null) {
            append(stored);
        }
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
        boolean removed = false;
        Iterator<Stored> oldestFirst = entries.values().iterator();
        while (oldestFirst.hasNext()) {
            if (oldestFirst.next().recordedAt().plus(ttl).isAfter(now)) {
                break;
            }
            oldestFirst.remove();
            removed = true;
        }
        if (removed && file != null) {
            rewrite();
        }
    }

    private void load() {
        if (!Files.exists(file)) {
            return;
        }
        Instant now = clock.instant();
        int lines = 0;
        try {
            List<String> content = Files.readAllLines(file, StandardCharsets.UTF_8);
            for (String line : content) {
                if (line.isBlank()) {
                    continue;
                }
                lines++;
                Stored stored = parse(line);
                if (stored == null) {
                    LOG.warn("dropping unreadable idempotency record in {}", file);
                    continue;
                }
                if (stored.recordedAt().plus(ttl).isAfter(now)) {
                    entries.remove(scoped(stored.principal(), stored.key()));
                    entries.put(scoped(stored.principal(), stored.key()), stored);
                }
            }
        } catch (IOException e) {
            throw new UncheckedIOException("cannot read idempotency records from " + file, e);
        }
        // Compact the file when it held expired or unreadable lines.
        if (lines != entries.size()) {
            rewrite();
        }
    }

    private static Stored parse(String line) {
        try {
            JsonNode node = MAPPER.readTree(line);
            String principal = node.get("principal").stringValue();
            String key = node.get("key").stringValue();
            String fingerprint = node.get("fingerprint").stringValue();
            Instant recordedAt = Instant.parse(node.get("recordedAt").stringValue());
            Resource resource =
                    ResourceCodec.fromJson(node.get("resource").toString().getBytes(StandardCharsets.UTF_8));
            return new Stored(recordedAt, principal, key, new Entry(fingerprint, resource));
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static String toLine(Stored stored) {
        ObjectNode node = MAPPER.createObjectNode();
        node.put("principal", stored.principal());
        node.put("key", stored.key());
        node.put("fingerprint", stored.entry().fingerprint());
        node.put("recordedAt", stored.recordedAt().toString());
        node.set("resource", ResourceCodec.toNode(stored.entry().resource()));
        return node.toString();
    }

    private void append(Stored stored) {
        try {
            Path parent = file.toAbsolutePath().getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            Files.writeString(
                    file,
                    toLine(stored) + "\n",
                    StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE,
                    StandardOpenOption.APPEND,
                    StandardOpenOption.WRITE);
        } catch (IOException e) {
            throw new UncheckedIOException("cannot record idempotency key in " + file, e);
        }
    }

    /** Replaces the file with the live records, through a temporary file so a crash leaves one of the two intact. */
    private void rewrite() {
        try {
            Path parent = file.toAbsolutePath().getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            List<String> lines = new ArrayList<>(entries.size());
            for (Stored stored : entries.values()) {
                lines.add(toLine(stored));
            }
            Path temp = file.resolveSibling(file.getFileName() + ".tmp");
            Files.write(temp, lines, StandardCharsets.UTF_8);
            Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException e) {
            throw new UncheckedIOException("cannot rewrite idempotency records in " + file, e);
        }
    }

    private static String scoped(String principal, String key) {
        return principal + "\n" + key;
    }
}
