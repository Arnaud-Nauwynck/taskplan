package org.taskplan.server.security;

import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Optional;
import org.taskplan.server.core.SharedSecrets;

/**
 * The bootstrap admin token of local and first-time deployments (PRD.md, Identity). It is generated on the first start, printed
 * once, and only its SHA-256 hash is kept, in the file given at construction. Without a file it does not exist: the file
 * is the only record of it, so deleting the file issues a new token on the next start.
 *
 * <p>When a configured token is given, its hash replaces the stored one at every start and nothing is printed. That is for
 * automation and tests, where the token must be known in advance.
 *
 * <p>Instances sharing a database keep the hash there instead of the file: deleting that record issues a new token.
 */
public final class BootstrapAdminToken {

    /** Prefix of every token, so secret scanners can recognise a leaked one. */
    public static final String PREFIX = "tp_";

    /** Name of the shared token hash. */
    static final String SHARED_HASH = "bootstrap-admin.sha256";

    private static final int TOKEN_BYTES = 32;
    private static final SecureRandom RANDOM = new SecureRandom();

    private final String hash;

    private BootstrapAdminToken(String hash) {
        this.hash = hash;
    }

    /**
     * Loads or creates the bootstrap token.
     *
     * @param file file holding the hash of the token
     * @param configured token given in configuration, or null to use the stored or a generated one
     * @param out where a newly generated token is printed, once
     */
    public static BootstrapAdminToken initialise(Path file, String configured, PrintStream out) throws IOException {
        if (configured != null && !configured.isBlank()) {
            String hash = sha256(configured);
            write(file, hash);
            return new BootstrapAdminToken(hash);
        }
        if (Files.exists(file)) {
            return new BootstrapAdminToken(
                    Files.readString(file, StandardCharsets.UTF_8).strip());
        }
        String token = newToken();
        String hash = sha256(token);
        write(file, hash);
        out.println("taskplan: bootstrap admin token (shown once, only its hash is stored in " + file + "): " + token);
        return new BootstrapAdminToken(hash);
    }

    /**
     * Loads or creates the bootstrap token of instances sharing a database. A configured token replaces the shared hash.
     * Otherwise the shared hash is used; when there is none yet it is taken from a hash file left by an earlier start, or
     * else from a new token, printed by the one instance that stored it.
     *
     * @param file hash file of an earlier start, read only
     */
    public static BootstrapAdminToken initialise(Path file, String configured, PrintStream out, SharedSecrets secrets)
            throws IOException {
        if (configured != null && !configured.isBlank()) {
            String hash = sha256(configured);
            secrets.put(SHARED_HASH, hash);
            return new BootstrapAdminToken(hash);
        }
        Optional<String> stored = secrets.get(SHARED_HASH);
        if (stored.isPresent()) {
            return new BootstrapAdminToken(stored.get());
        }
        if (Files.exists(file)) {
            String hash = Files.readString(file, StandardCharsets.UTF_8).strip();
            return new BootstrapAdminToken(secrets.putIfAbsent(SHARED_HASH, hash));
        }
        String token = newToken();
        String hash = sha256(token);
        String kept = secrets.putIfAbsent(SHARED_HASH, hash);
        if (kept.equals(hash)) {
            out.println(
                    "taskplan: bootstrap admin token (shown once, only its hash is stored in the database): " + token);
        }
        return new BootstrapAdminToken(kept);
    }

    private static String newToken() {
        byte[] random = new byte[TOKEN_BYTES];
        RANDOM.nextBytes(random);
        return PREFIX + Base64.getUrlEncoder().withoutPadding().encodeToString(random);
    }

    /** Whether the presented token is the bootstrap token. Compares hashes in constant time. */
    public boolean matches(String presented) {
        return MessageDigest.isEqual(
                hash.getBytes(StandardCharsets.US_ASCII), sha256(presented).getBytes(StandardCharsets.US_ASCII));
    }

    private static void write(Path file, String hash) throws IOException {
        Path parent = file.toAbsolutePath().getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        Files.writeString(file, hash + "\n", StandardCharsets.UTF_8);
    }

    static String sha256(String token) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(token.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is not available", e);
        }
    }
}
