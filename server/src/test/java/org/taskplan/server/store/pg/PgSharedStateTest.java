package org.taskplan.server.store.pg;

import static org.assertj.core.api.Assertions.assertThat;

import com.nimbusds.jwt.JWTClaimsSet;
import com.zaxxer.hikari.HikariDataSource;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.taskplan.server.core.IdempotencyRecords.Reservation;
import org.taskplan.server.core.Resource;
import org.taskplan.server.security.ApiKeys;
import org.taskplan.server.security.BootstrapAdminToken;
import org.taskplan.server.security.TokenSigner;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/** Idempotency records and server secrets as two instances on one database see them, each with its own data dir. */
class PgSharedStateTest {

    private static final Instant T0 = Instant.parse("2026-12-19T09:00:00Z");
    private static final Duration TTL = Duration.ofHours(24);
    private static final Duration PENDING = Duration.ofMinutes(1);
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private static HikariDataSource dataSourceA;
    private static HikariDataSource dataSourceB;

    @TempDir
    Path dirA;

    @TempDir
    Path dirB;

    @BeforeAll
    static void openDatabase() {
        dataSourceA = PgTestDatabase.open();
        dataSourceB = PgTestDatabase.open();
    }

    @AfterAll
    static void closeDatabase() {
        if (dataSourceA != null) {
            dataSourceA.close();
        }
        if (dataSourceB != null) {
            dataSourceB.close();
        }
    }

    @BeforeEach
    void clean() {
        PgTestDatabase.clean(dataSourceA);
    }

    @Test
    void aCreateRecordedByOneInstanceIsReplayedByTheOther() {
        try (Reservation reservation = records(dataSourceA, T0).reserve("alice", "k")) {
            assertThat(reservation.first()).isEmpty();
            reservation.record("fp", task("t1"));
        }

        try (Reservation reservation = records(dataSourceB, T0).reserve("alice", "k")) {
            assertThat(reservation.first()).hasValueSatisfying(entry -> {
                assertThat(entry.fingerprint()).isEqualTo("fp");
                assertThat(entry.resource().id()).isEqualTo("t1");
            });
        }
        try (Reservation reservation = records(dataSourceB, T0).reserve("bob", "k")) {
            assertThat(reservation.first()).isEmpty();
        }
        try (Reservation reservation = records(dataSourceB, T0.plus(TTL)).reserve("alice", "k")) {
            assertThat(reservation.first()).isEmpty();
        }
    }

    @Test
    void aConcurrentRequestWaitsForTheHolderOfTheKey() throws Exception {
        CompletableFuture<String> second;
        try (Reservation reservation = records(dataSourceA, T0).reserve("alice", "k")) {
            second = CompletableFuture.supplyAsync(() -> {
                try (Reservation other = records(dataSourceB, T0).reserve("alice", "k")) {
                    return other.first().map(entry -> entry.resource().id()).orElse("none");
                }
            });
            Thread.sleep(300);
            assertThat(second).isNotDone();
            reservation.record("fp", task("t1"));
        }

        assertThat(second.get(20, TimeUnit.SECONDS)).isEqualTo("t1");
    }

    @Test
    void aKeyIsFreeAgainAfterAFailedCreateOrADeadHolder() {
        records(dataSourceA, T0).reserve("alice", "failed").close();
        try (Reservation reservation = records(dataSourceB, T0).reserve("alice", "failed")) {
            assertThat(reservation.first()).isEmpty();
        }

        Reservation dead = records(dataSourceA, T0).reserve("alice", "dead");
        try (Reservation reservation = records(dataSourceB, T0.plus(PENDING)).reserve("alice", "dead")) {
            assertThat(reservation.first()).isEmpty();
            // the late holder can no longer free or overwrite the key of the new one
            dead.record("late", task("late"));
            dead.close();
            reservation.record("fp", task("t1"));
        }
        try (Reservation reservation = records(dataSourceA, T0.plus(PENDING)).reserve("alice", "dead")) {
            assertThat(reservation.first())
                    .hasValueSatisfying(entry -> assertThat(entry.fingerprint()).isEqualTo("fp"));
        }
    }

    @Test
    void instancesShareTheApiKeyPepper() throws IOException {
        Clock clock = Clock.fixed(T0, ZoneOffset.UTC);
        try (PgResourceStore store = new PgResourceStore(dataSourceA, clock)) {
            ObjectNode body = JSON.createObjectNode().put("serviceAccount", "runner");
            store.create(resource("service-account", "runner", JSON.createObjectNode()));
            ApiKeys a = ApiKeys.open(store, clock, dirA.resolve("pepper"), new PgSharedSecrets(dataSourceA));
            ApiKeys b = ApiKeys.open(store, clock, dirB.resolve("pepper"), new PgSharedSecrets(dataSourceB));
            String secret = a.issue(body);
            store.create(resource("api-key", "key", body));

            assertThat(b.authenticate(secret)).isPresent();
            assertThat(dirA.resolve("pepper")).doesNotExist();
            a.close();
            b.close();
        }
    }

    @Test
    void instancesShareTheSigningKeysUnlessAFileIsConfigured() throws IOException {
        TokenSigner a = TokenSigner.open(dirA.resolve("keys.jwks"), new PgSharedSecrets(dataSourceA));
        TokenSigner b = TokenSigner.open(dirB.resolve("keys.jwks"), new PgSharedSecrets(dataSourceB));
        String token = a.sign(new JWTClaimsSet.Builder().subject("s").build());

        assertThat(b.verify(token)).isPresent();
        assertThat(dirA.resolve("keys.jwks")).doesNotExist();

        TokenSigner.open(dirB.resolve("own.jwks"));
        TokenSigner configured = TokenSigner.open(dirB.resolve("own.jwks"), new PgSharedSecrets(dataSourceB));
        assertThat(configured.verify(token)).isEmpty();
    }

    @Test
    void theBootstrapTokenIsGeneratedOnceAndAcceptedByEveryInstance() throws IOException {
        ByteArrayOutputStream printed = new ByteArrayOutputStream();
        PrintStream out = new PrintStream(printed, true, StandardCharsets.UTF_8);
        BootstrapAdminToken.initialise(dirA.resolve("hash"), null, out, new PgSharedSecrets(dataSourceA));
        String line = printed.toString(StandardCharsets.UTF_8).strip();
        String token = line.substring(line.lastIndexOf(' ') + 1);
        printed.reset();

        BootstrapAdminToken b =
                BootstrapAdminToken.initialise(dirB.resolve("hash"), null, out, new PgSharedSecrets(dataSourceB));

        assertThat(b.matches(token)).isTrue();
        assertThat(printed.size()).isZero();
        assertThat(Files.exists(dirA.resolve("hash"))).isFalse();

        BootstrapAdminToken.initialise(dirA.resolve("hash"), "tp_configured", out, new PgSharedSecrets(dataSourceA));
        BootstrapAdminToken later =
                BootstrapAdminToken.initialise(dirB.resolve("hash"), null, out, new PgSharedSecrets(dataSourceB));
        assertThat(later.matches("tp_configured")).isTrue();
    }

    private static PgIdempotencyRecords records(HikariDataSource dataSource, Instant now) {
        return new PgIdempotencyRecords(dataSource, Clock.fixed(now, ZoneOffset.UTC), TTL, PENDING);
    }

    private static Resource task(String id) {
        return resource("task", id, JSON.createObjectNode());
    }

    private static Resource resource(String type, String id, ObjectNode body) {
        return new Resource(type, "root", id, 0, T0, T0, "agent-1", "agent-1", null, null, body);
    }
}
