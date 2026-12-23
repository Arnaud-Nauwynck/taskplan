package org.taskplan.operator;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import org.taskplan.client.api.ApiClient;
import org.taskplan.client.api.ApiException;
import org.taskplan.client.api.ListPage;
import org.taskplan.client.api.WatchItem;
import org.taskplan.client.model.Resource;
import tools.jackson.databind.node.ObjectNode;

/**
 * An in-memory API for tests, shared by several principals: it applies the lease rules of the server (an expired lease is
 * absent, a create on an absent key succeeds, patch and delete are the holder's only, {@code If-Match} is compare-and-set).
 * Resources of other types are stored plainly and listed back.
 */
final class FakeLeaseApi {

    /** A stored resource and its lease fields. */
    private record Stored(Resource resource, String holder, Duration ttl, Instant expireTime) {}

    private final Clock clock;
    private final Map<String, Stored> store = new HashMap<>(); // guarded by this
    private final AtomicBoolean failPatches = new AtomicBoolean();
    private long versions = 1;

    FakeLeaseApi(Clock clock) {
        this.clock = clock;
    }

    /** A client acting as {@code principal}. */
    ApiClient as(String principal) {
        return new Client(principal);
    }

    /** Makes every patch fail with 500, to simulate an unreachable server for renewals. */
    void failPatches(boolean fail) {
        failPatches.set(fail);
    }

    /** Stores a plain resource of {@code type} (not a lease). */
    synchronized void put(String plan, String type, String id) {
        store.put(key(plan, type, id), new Stored(resource(plan, type, id, versions++), null, null, null));
    }

    private static String key(String plan, String type, String id) {
        return plan + "/" + type + "/" + id;
    }

    private static Resource resource(String plan, String type, String id, long version) {
        return new Resource(type, plan, id, version, null, null, null, null, null, null, null, null, null, null);
    }

    /** The stored lease of {@code id} in the root plan, or null when absent or expired. */
    private Stored live(String plan, String type, String id) {
        Stored stored = store.get(key(plan, type, id));
        if (stored == null) {
            return null;
        }
        if (stored.expireTime() != null && !clock.instant().isBefore(stored.expireTime())) {
            return null;
        }
        return stored;
    }

    /** The holder of the live lease of {@code id}, or null. */
    synchronized String holderOf(String id) {
        Stored stored = live(ROOT, "lease", id);
        return stored == null ? null : stored.holder();
    }

    /** Whether a live lease of {@code id} exists. */
    synchronized boolean hasLease(String id) {
        return live(ROOT, "lease", id) != null;
    }

    static final String ROOT = "root";

    private final class Client implements ApiClient {
        private final String principal;

        Client(String principal) {
            this.principal = principal;
        }

        @Override
        public Resource get(String plan, String type, String id) {
            synchronized (FakeLeaseApi.this) {
                Stored stored = live(plan, type, id);
                if (stored == null) {
                    throw new ApiException(404, "not found", "");
                }
                return stored.resource();
            }
        }

        @Override
        public ListPage list(ListOptions options) {
            synchronized (FakeLeaseApi.this) {
                List<Resource> items = new ArrayList<>();
                for (Stored stored : store.values()) {
                    Resource r = stored.resource();
                    if (r.plan().equals(options.plan()) && r.type().equals(options.type())) {
                        if (live(r.plan(), r.type(), r.id()) != null) {
                            items.add(r);
                        }
                    }
                }
                return new ListPage(items, versions, null);
            }
        }

        @Override
        public Resource create(String plan, String type, ObjectNode body) {
            synchronized (FakeLeaseApi.this) {
                String id = body.get("id").asString();
                if (live(plan, type, id) != null) {
                    throw new ApiException(409, "already exists", "");
                }
                Duration ttl = Duration.parse(body.get("ttl").asString());
                Instant expire = clock.instant().plus(ttl);
                Resource created = resource(plan, type, id, versions++);
                store.put(key(plan, type, id), new Stored(created, principal, ttl, expire));
                return created;
            }
        }

        @Override
        public Resource patch(String plan, String type, String id, ObjectNode patch, Long expectedVersion) {
            if (failPatches.get()) {
                throw new ApiException(500, "server unavailable", "");
            }
            synchronized (FakeLeaseApi.this) {
                Stored stored = live(plan, type, id);
                if (stored == null) {
                    throw new ApiException(404, "not found", "");
                }
                if (!principal.equals(stored.holder())) {
                    throw new ApiException(409, "held by another principal", "");
                }
                if (expectedVersion != null
                        && !expectedVersion.equals(stored.resource().version())) {
                    throw new ApiException(409, "version conflict", "");
                }
                Duration ttl =
                        patch.has("ttl") ? Duration.parse(patch.get("ttl").asString()) : stored.ttl();
                Resource renewed = resource(plan, type, id, versions++);
                store.put(
                        key(plan, type, id),
                        new Stored(
                                renewed, stored.holder(), ttl, clock.instant().plus(ttl)));
                return renewed;
            }
        }

        @Override
        public Resource delete(String plan, String type, String id, Long expectedVersion) {
            synchronized (FakeLeaseApi.this) {
                Stored stored = live(plan, type, id);
                if (stored == null) {
                    throw new ApiException(404, "not found", "");
                }
                if (!principal.equals(stored.holder())) {
                    throw new ApiException(409, "held by another principal", "");
                }
                store.remove(key(plan, type, id));
                return stored.resource();
            }
        }

        @Override
        public ApiWatch watch(WatchOptions options) {
            return new ApiWatch() {
                @Override
                public WatchItem next(Duration idle) throws InterruptedException {
                    Thread.sleep(idle.toMillis());
                    return new WatchItem.Idle();
                }

                @Override
                public void close() {}
            };
        }
    }

    /** A clock the test moves by hand. */
    static final class ManualClock extends Clock {
        private Instant now;

        ManualClock(Instant start) {
            this.now = start;
        }

        void advance(Duration d) {
            now = now.plus(d);
        }

        @Override
        public ZoneId getZone() {
            return ZoneId.of("UTC");
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }
}
