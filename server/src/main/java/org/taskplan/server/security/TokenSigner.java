package org.taskplan.server.security;

import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.JWSVerifier;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.crypto.RSASSAVerifier;
import com.nimbusds.jose.jwk.JWK;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.text.ParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * The server keys that sign scoped tokens (PRD-technical.md, Security: service-account tokens are JWTs signed by the server).
 *
 * <p>The keys are RSA, kept with their private parts in one JWKS file under the data directory, created on the first start.
 * Tokens are signed with the last key of the file and verified with any key of it, found by the {@code kid} in the token
 * header. {@link #rotate()} appends a new signing key; the older keys stay published and verifiable until they are removed
 * from the file, so tokens issued before a rotation keep working until they expire. {@link #publicJwks()} is the document
 * served at {@code /api/v1/jwks.json}.
 */
public final class TokenSigner {

    /** Bits of the generated RSA keys. */
    static final int KEY_BITS = 2048;

    private final Path file;
    private final List<RSAKey> keys;

    private TokenSigner(Path file, List<RSAKey> keys) {
        this.file = file;
        this.keys = keys;
    }

    /**
     * Opens the key file, creating it with one key when it does not exist.
     *
     * @throws IOException when the file cannot be read or written
     * @throws IllegalStateException when the file does not hold usable RSA keys
     */
    public static TokenSigner open(Path file) throws IOException {
        List<RSAKey> keys = new ArrayList<>();
        if (Files.exists(file)) {
            try {
                for (JWK jwk : JWKSet.parse(Files.readString(file, StandardCharsets.UTF_8))
                        .getKeys()) {
                    if (jwk instanceof RSAKey rsa && rsa.isPrivate()) {
                        keys.add(rsa);
                    }
                }
            } catch (ParseException e) {
                throw new IllegalStateException("token signing keys in " + file + " are not a JWKS", e);
            }
            if (keys.isEmpty()) {
                throw new IllegalStateException("token signing keys in " + file + " hold no private RSA key");
            }
        }
        TokenSigner signer = new TokenSigner(file, keys);
        if (keys.isEmpty()) {
            signer.rotate();
        }
        return signer;
    }

    /**
     * Adds a new signing key and writes the file. Tokens signed from now on carry its key id.
     *
     * @throws IOException when the file cannot be written
     */
    public synchronized void rotate() throws IOException {
        try {
            keys.add(new RSAKeyGenerator(KEY_BITS)
                    .keyID("k-" + UUID.randomUUID())
                    .generate());
        } catch (JOSEException e) {
            throw new IllegalStateException("cannot generate a token signing key", e);
        }
        write();
    }

    private void write() throws IOException {
        Path parent = file.toAbsolutePath().getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        Files.writeString(file, new JWKSet(new ArrayList<JWK>(keys)).toString(false) + "\n", StandardCharsets.UTF_8);
        try {
            Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-------"));
        } catch (UnsupportedOperationException e) {
            // Not a POSIX file system: the directory's access rights are all there is.
        }
    }

    /** Signs the claims with the current key; the header names the key by its {@code kid}. */
    public synchronized String sign(JWTClaimsSet claims) {
        RSAKey current = keys.get(keys.size() - 1);
        try {
            SignedJWT jwt = new SignedJWT(
                    new JWSHeader.Builder(JWSAlgorithm.RS256)
                            .keyID(current.getKeyID())
                            .build(),
                    claims);
            jwt.sign(new RSASSASigner(current));
            return jwt.serialize();
        } catch (JOSEException e) {
            throw new IllegalStateException("cannot sign a token", e);
        }
    }

    /**
     * The claims of a token whose signature checks out with a published key, or empty when the token is malformed, names an
     * unknown key, or has a bad signature. Expiry and issuer are the caller's to check.
     */
    public synchronized Optional<JWTClaimsSet> verify(String token) {
        try {
            SignedJWT jwt = SignedJWT.parse(token);
            if (!JWSAlgorithm.RS256.equals(jwt.getHeader().getAlgorithm())) {
                return Optional.empty();
            }
            String kid = jwt.getHeader().getKeyID();
            RSAKey key = keys.stream()
                    .filter(candidate -> candidate.getKeyID().equals(kid))
                    .findFirst()
                    .orElse(null);
            if (key == null) {
                return Optional.empty();
            }
            JWSVerifier verifier = new RSASSAVerifier(key.toPublicJWK());
            if (!jwt.verify(verifier)) {
                return Optional.empty();
            }
            return Optional.of(jwt.getJWTClaimsSet());
        } catch (ParseException | JOSEException | IllegalStateException e) {
            return Optional.empty();
        }
    }

    /** The public keys as a JWKS document, without private parts. */
    public synchronized String publicJwks() {
        List<JWK> publicKeys = new ArrayList<>();
        for (RSAKey key : keys) {
            publicKeys.add(key.toPublicJWK());
        }
        return new JWKSet(publicKeys).toString(true);
    }
}
