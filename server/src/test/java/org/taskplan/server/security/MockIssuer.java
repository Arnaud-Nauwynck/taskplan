package org.taskplan.server.security;

import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.NoSuchAlgorithmException;
import java.security.interfaces.RSAPrivateKey;
import java.security.interfaces.RSAPublicKey;
import java.time.Instant;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

/**
 * An OpenID Connect issuer for tests: serves a discovery document and a JWKS over HTTP, and signs access tokens with the
 * key it currently publishes. {@link #rotate()} replaces the key, as a provider does when it rotates its signing keys.
 */
final class MockIssuer implements AutoCloseable {

    static final String AUDIENCE = "taskplan";

    private final HttpServer server;
    private final String issuer;
    private final AtomicReference<KeyPair> current = new AtomicReference<>();
    private final AtomicReference<String> currentKid = new AtomicReference<>();
    private int generation;

    MockIssuer() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        issuer = "http://127.0.0.1:" + server.getAddress().getPort();
        server.createContext("/.well-known/openid-configuration", exchange -> {
            String body = "{\"issuer\":\"" + issuer + "\",\"jwks_uri\":\"" + issuer + "/jwks\"}";
            respond(exchange, body);
        });
        server.createContext("/jwks", exchange -> respond(exchange, jwks()));
        server.start();
        rotate();
    }

    /** The issuer URI, which is also the base URL of the server. */
    String issuer() {
        return issuer;
    }

    /** Publishes a new signing key; tokens signed with the previous key no longer verify. */
    synchronized void rotate() {
        try {
            KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
            generator.initialize(2048);
            current.set(generator.generateKeyPair());
            generation++;
            currentKid.set("key-" + generation);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** A signed access token of this issuer, valid for ten minutes, for the given claims on top of the defaults. */
    String token(Map<String, Object> claims) {
        return signedWith(current.get(), currentKid.get(), claims, Instant.now().plusSeconds(600));
    }

    /** A token signed with a key this issuer does not publish. */
    String tokenFromUnknownKey(Map<String, Object> claims) {
        try {
            KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
            generator.initialize(2048);
            return signedWith(
                    generator.generateKeyPair(),
                    "unknown",
                    claims,
                    Instant.now().plusSeconds(600));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** A token of this issuer that expired a minute ago. */
    String expiredToken(Map<String, Object> claims) {
        return signedWith(current.get(), currentKid.get(), claims, Instant.now().minusSeconds(60));
    }

    RSAPublicKey publicKey() {
        return (RSAPublicKey) current.get().getPublic();
    }

    private String signedWith(KeyPair pair, String kid, Map<String, Object> claims, Instant expires) {
        JWTClaimsSet.Builder builder = new JWTClaimsSet.Builder()
                .issuer(issuer)
                .audience(List.of(AUDIENCE))
                .issueTime(Date.from(Instant.now().minusSeconds(120)))
                .expirationTime(Date.from(expires));
        claims.forEach(builder::claim);
        SignedJWT jwt = new SignedJWT(
                new JWSHeader.Builder(JWSAlgorithm.RS256).keyID(kid).build(), builder.build());
        try {
            jwt.sign(new RSASSASigner((RSAPrivateKey) pair.getPrivate()));
        } catch (JOSEException e) {
            throw new IllegalStateException(e);
        }
        return jwt.serialize();
    }

    private String jwks() {
        RSAKey key = new RSAKey.Builder((RSAPublicKey) current.get().getPublic())
                .keyID(currentKid.get())
                .build();
        return "{\"keys\":[" + key.toPublicJWK().toJSONString() + "]}";
    }

    private static void respond(com.sun.net.httpserver.HttpExchange exchange, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(200, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }

    @Override
    public void close() {
        server.stop(0);
    }
}
