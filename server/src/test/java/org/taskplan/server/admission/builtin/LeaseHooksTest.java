package org.taskplan.server.admission.builtin;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.Test;
import org.taskplan.server.admission.AdmissionChain;
import org.taskplan.server.admission.AdmissionHook;
import org.taskplan.server.admission.AdmissionRequest;
import org.taskplan.server.admission.AdmissionResponse;
import org.taskplan.server.core.Resource;
import org.taskplan.server.core.ResourceKey;
import org.taskplan.server.core.ResourceStore;
import org.taskplan.server.security.Authorizer;
import org.taskplan.server.security.BuiltinRoles;
import org.taskplan.server.security.Principal;
import org.taskplan.server.security.Principals;
import org.taskplan.server.store.memory.InMemoryResourceStore;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/** The built-in hooks of the {@code lease} type (PRD.md, Built-in type: lease). */
class LeaseHooksTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final Instant NOW = Instant.parse("2026-12-22T10:00:00Z");
    private static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);
    private static final Duration DEFAULT_TTL = Duration.ofMinutes(30);
    private static final Duration MAX_TTL = Duration.ofHours(24);
    private static final Principal ALICE = Principal.user("alice");
    private static final Principal BOB = Principal.user("bob");
    private static final Principal ADMIN = Principal.user(Authorizer.BREAK_GLASS_ADMIN);

    private final ResourceStore store = new InMemoryResourceStore(CLOCK);
    private final Authorizer authorizer = seededAuthorizer();
    private final LeaseStampHook stamp = new LeaseStampHook(CLOCK, DEFAULT_TTL, MAX_TTL);
    private final LeaseHolderCheckHook holderCheck = new LeaseHolderCheckHook(authorizer);

    private Authorizer seededAuthorizer() {
        BuiltinRoles.seed(store, CLOCK);
        return new Authorizer(store, Set.of(ADMIN));
    }

    private static ObjectNode json(String text) {
        return (ObjectNode) JSON.readTree(text);
    }

    private static AdmissionRequest request(
            AdmissionRequest.Verb verb, String user, ObjectNode object, ObjectNode old) {
        return new AdmissionRequest("uid", verb, "lease", "proj", "2026-12-22:7", user, object, old, false);
    }

    private static final String HELD_BY_ALICE = "{\"resourceType\":\"task\",\"holder\":\"user:alice\","
            + "\"acquiredTime\":\"2026-12-22T09:00:00Z\",\"renewTime\":\"2026-12-22T09:00:00Z\","
            + "\"expireTime\":\"2026-12-22T09:30:00Z\",\"ttl\":\"PT30M\"}";

    /** Runs a write through the real chain with the stamp hook alone, as the write path does. */
    private ObjectNode stamped(AdmissionRequest.Verb verb, String user, ObjectNode object, ObjectNode old) {
        AdmissionChain chain = new AdmissionChain(List.of(stamp));
        return chain.admit(request(verb, user, object, old), stored -> {});
    }

    private AdmissionResponse holderReview(Principal principal, AdmissionRequest request) {
        return Principals.runAs(principal, () -> holderCheck.review(request));
    }

    @Test
    void stampIsMutatingAndSetsHolderExpiryAndDefaultTtlOnCreate() {
        assertThat(stamp.phase()).isEqualTo(AdmissionHook.Phase.MUTATING);
        ObjectNode applied = stamped(
                AdmissionRequest.Verb.CREATE,
                "user:alice",
                json("{\"resourceType\":\"task\",\"holder\":\"user:mallory\",\"expireTime\":\"2099-01-01T00:00:00Z\"}"),
                null);
        assertThat(applied.get("holder").stringValue()).isEqualTo("user:alice");
        assertThat(applied.get("acquiredTime").stringValue()).isEqualTo(NOW.toString());
        assertThat(applied.get("renewTime").stringValue()).isEqualTo(NOW.toString());
        assertThat(applied.get("expireTime").stringValue())
                .isEqualTo(NOW.plus(DEFAULT_TTL).toString());
    }

    @Test
    void requestedTtlIsUsedAndCappedAtTheMaximum() {
        ObjectNode short10 = stamped(
                AdmissionRequest.Verb.CREATE,
                "user:alice",
                json("{\"resourceType\":\"task\",\"ttl\":\"PT10M\"}"),
                null);
        assertThat(short10.get("expireTime").stringValue())
                .isEqualTo(NOW.plusSeconds(600).toString());
        ObjectNode capped = stamped(
                AdmissionRequest.Verb.CREATE, "user:alice", json("{\"resourceType\":\"task\",\"ttl\":\"P30D\"}"), null);
        assertThat(capped.get("expireTime").stringValue())
                .isEqualTo(NOW.plus(MAX_TTL).toString());
    }

    @Test
    void invalidTtlIsRejectedWith422() {
        for (String ttl : List.of("\"soon\"", "\"PT0S\"", "\"-PT5M\"", "90")) {
            AdmissionResponse response = stamp.review(request(
                    AdmissionRequest.Verb.CREATE,
                    "user:alice",
                    json("{\"resourceType\":\"task\",\"ttl\":" + ttl + "}"),
                    null));
            assertThat(response.allowed()).as(ttl).isFalse();
            assertThat(response.code()).as(ttl).isEqualTo(422);
        }
    }

    @Test
    void renewRestampsExpiryButKeepsHolderAndAcquisition() {
        ObjectNode renewed = stamped(
                AdmissionRequest.Verb.PATCH,
                "user:alice",
                json("{\"resourceType\":\"task\",\"holder\":\"user:alice\",\"acquiredTime\":\"2000-01-01T00:00:00Z\","
                        + "\"ttl\":\"PT30M\",\"renewTime\":\"2000-01-01T00:00:00Z\"}"),
                json(HELD_BY_ALICE));
        assertThat(renewed.get("holder").stringValue()).isEqualTo("user:alice");
        assertThat(renewed.get("acquiredTime").stringValue()).isEqualTo("2026-12-22T09:00:00Z");
        assertThat(renewed.get("renewTime").stringValue()).isEqualTo(NOW.toString());
        assertThat(renewed.get("expireTime").stringValue())
                .isEqualTo(NOW.plus(DEFAULT_TTL).toString());
    }

    @Test
    void changingOrRemovingTheHolderIsRejectedWith422() {
        String other = "{\"resourceType\":\"task\",\"holder\":\"user:bob\"}";
        String none = "{\"resourceType\":\"task\"}";
        for (AdmissionResponse response : List.of(
                stamp.review(request(AdmissionRequest.Verb.PATCH, "user:alice", json(other), json(HELD_BY_ALICE))),
                stamp.review(request(AdmissionRequest.Verb.REPLACE, "user:alice", json(other), json(HELD_BY_ALICE))),
                stamp.review(request(AdmissionRequest.Verb.PATCH, "user:alice", json(none), json(HELD_BY_ALICE))))) {
            assertThat(response.allowed()).isFalse();
            assertThat(response.code()).isEqualTo(422);
        }
        ObjectNode replaced = stamped(AdmissionRequest.Verb.REPLACE, "user:alice", json(none), json(HELD_BY_ALICE));
        assertThat(replaced.get("holder").stringValue()).isEqualTo("user:alice");
    }

    @Test
    void workspaceIsImmutableEvenForAnAdmin() {
        String bound = HELD_BY_ALICE.replace("}", ",\"workspace\":\"ws1\"}");
        String moved = HELD_BY_ALICE.replace("}", ",\"workspace\":\"ws2\"}");
        for (String[] change : new String[][] {{moved, bound}, {bound, HELD_BY_ALICE}, {HELD_BY_ALICE, bound}}) {
            for (Principal principal : List.of(ALICE, ADMIN)) {
                AdmissionResponse response = holderReview(
                        principal,
                        request(AdmissionRequest.Verb.PATCH, principal.id(), json(change[0]), json(change[1])));
                assertThat(response.code()).isEqualTo(422);
            }
        }
    }

    @Test
    void holderMayRenewAndReleaseItsLease() {
        assertThat(holderReview(
                                ALICE,
                                request(
                                        AdmissionRequest.Verb.PATCH,
                                        "user:alice",
                                        json(HELD_BY_ALICE),
                                        json(HELD_BY_ALICE)))
                        .allowed())
                .isTrue();
        assertThat(holderReview(ALICE, request(AdmissionRequest.Verb.DELETE, "user:alice", null, json(HELD_BY_ALICE)))
                        .allowed())
                .isTrue();
    }

    @Test
    void nonHolderRenewAndReleaseAreRejectedWith409() {
        AdmissionResponse renew = holderReview(
                BOB, request(AdmissionRequest.Verb.PATCH, "user:bob", json(HELD_BY_ALICE), json(HELD_BY_ALICE)));
        assertThat(renew.allowed()).isFalse();
        assertThat(renew.code()).isEqualTo(409);
        AdmissionResponse release =
                holderReview(BOB, request(AdmissionRequest.Verb.DELETE, "user:bob", null, json(HELD_BY_ALICE)));
        assertThat(release.allowed()).isFalse();
        assertThat(release.code()).isEqualTo(409);
    }

    @Test
    void adminMayRenewAndReleaseAnotherPrincipalsLease() {
        assertThat(holderReview(
                                ADMIN,
                                request(
                                        AdmissionRequest.Verb.PATCH,
                                        "user:admin",
                                        json(HELD_BY_ALICE),
                                        json(HELD_BY_ALICE)))
                        .allowed())
                .isTrue();
        assertThat(holderReview(ADMIN, request(AdmissionRequest.Verb.DELETE, "user:admin", null, json(HELD_BY_ALICE)))
                        .allowed())
                .isTrue();
    }

    @Test
    void creatingOverAFreeIdIsNotCheckedByTheHolderHook() {
        assertThat(holderReview(BOB, request(AdmissionRequest.Verb.CREATE, "user:bob", json(HELD_BY_ALICE), null))
                        .allowed())
                .isTrue();
    }

    @Test
    void resourceTypeIsImmutable() {
        AdmissionResponse response = holderReview(
                ALICE,
                request(
                        AdmissionRequest.Verb.PATCH,
                        "user:alice",
                        json(HELD_BY_ALICE.replace("\"task\"", "\"operator\"")),
                        json(HELD_BY_ALICE)));
        assertThat(response.code()).isEqualTo(422);
    }

    @Test
    void concurrentClaimsOfOneLeaseLetExactlyOneWin() throws Exception {
        int claimants = 50;
        ResourceKey key = new ResourceKey("lease", "proj", "2026-12-22:7");
        ExecutorService pool = Executors.newFixedThreadPool(claimants);
        CountDownLatch start = new CountDownLatch(1);
        try {
            List<Future<Boolean>> results = new ArrayList<>();
            for (int i = 0; i < claimants; i++) {
                Resource claim = new Resource(
                        "lease",
                        "proj",
                        "2026-12-22:7",
                        0,
                        NOW,
                        NOW,
                        "user:c" + i,
                        "user:c" + i,
                        Map.of(),
                        NOW.plus(DEFAULT_TTL),
                        json("{\"resourceType\":\"task\",\"holder\":\"user:c" + i + "\"}"));
                results.add(pool.submit(() -> {
                    start.await();
                    try {
                        store.create(claim);
                        return true;
                    } catch (RuntimeException alreadyHeld) {
                        return false;
                    }
                }));
            }
            start.countDown();
            int winners = 0;
            for (Future<Boolean> result : results) {
                if (result.get()) {
                    winners++;
                }
            }
            assertThat(winners).isEqualTo(1);
        } finally {
            pool.shutdownNow();
        }
        assertThat(store.get(key)).isPresent();
    }

    @Test
    void expiredLeaseCanBeReclaimedWithoutWaitingForTheReaper() {
        Instant past = NOW.minusSeconds(60);
        store.create(new Resource(
                "lease",
                "proj",
                "2026-12-22:7",
                0,
                past,
                past,
                "user:alice",
                "user:alice",
                Map.of(),
                past.plusSeconds(1),
                json("{\"resourceType\":\"task\",\"holder\":\"user:alice\"}")));
        assertThat(store.get(new ResourceKey("lease", "proj", "2026-12-22:7"))).isEmpty();
        Resource reclaimed = store.create(new Resource(
                "lease",
                "proj",
                "2026-12-22:7",
                0,
                NOW,
                NOW,
                "user:bob",
                "user:bob",
                Map.of(),
                NOW.plus(DEFAULT_TTL),
                json("{\"resourceType\":\"task\",\"holder\":\"user:bob\"}")));
        assertThat(reclaimed.body().get("holder").stringValue()).isEqualTo("user:bob");
    }
}
