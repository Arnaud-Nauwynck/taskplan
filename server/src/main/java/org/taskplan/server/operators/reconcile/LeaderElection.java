package org.taskplan.server.operators.reconcile;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.taskplan.server.core.ApiExceptions.AlreadyExistsException;
import org.taskplan.server.core.ApiExceptions.NotFoundException;
import org.taskplan.server.core.ApiExceptions.VersionConflictException;
import org.taskplan.server.core.Resource;
import org.taskplan.server.core.ResourceKey;
import org.taskplan.server.operators.client.ApiClient;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * Leader election of one operator through the lease {@code operator.<name>} (dec-operators, PRD.md Operators): one replica
 * of an operator runs its workers at a time.
 *
 * <p>Each call of {@link #tick} acquires or renews the lease: create it when absent, renew it with a compare-and-set on its
 * version (If-Match) while held, and adopt it after a restart of the same identity. The server stamps {@code holder} with the
 * principal of the call, which is the same for all replicas of an operator, so the replica identity is kept in {@code agent}:
 * a lease is held by this instance when its {@code agent} is this instance's identity.
 *
 * <p>A lease that expires is absent to reads, so after a failover the next acquire creates it again. A replica that cannot
 * renew loses leadership at once when the lease is gone or changed, and after the TTL with no successful renewal when the
 * API is unreachable.
 */
public final class LeaderElection {

    private static final Logger LOG = LoggerFactory.getLogger(LeaderElection.class);
    private static final JsonMapper JSON = JsonMapper.builder().build();

    /** Type of the lease an operator holds for its leadership. */
    public static final String LEASE_TYPE = "lease";

    /** The {@code resourceType} of an operator lease. */
    public static final String OPERATOR_RESOURCE_TYPE = "operator";

    private final ApiClient api;
    private final String plan;
    private final String operator;
    private final String identity;
    private final Duration ttl;
    private final Clock clock;
    private final ResourceKey key;

    private boolean leading; // guarded by this
    private long version; // version of the lease when leading; guarded by this
    private Instant lastRenewed; // guarded by this
    private boolean stopped; // guarded by this

    /**
     * @param api the client, running as the operator's principal
     * @param plan the plan the operator lease lives in
     * @param operator the operator name, the lease is {@code operator.<operator>}
     * @param identity this replica's identity, unique among the replicas of the operator
     * @param ttl the lease lifetime; the controller renews every {@code ttl / 3}
     */
    public LeaderElection(ApiClient api, String plan, String operator, String identity, Duration ttl, Clock clock) {
        if (ttl.isNegative() || ttl.isZero()) {
            throw new IllegalArgumentException("lease ttl must be positive");
        }
        this.api = api;
        this.plan = plan;
        this.operator = operator;
        this.identity = identity;
        this.ttl = ttl;
        this.clock = clock;
        this.key = new ResourceKey(LEASE_TYPE, plan, leaseId(operator));
    }

    /** The id of the lease of {@code operator}. */
    public static String leaseId(String operator) {
        return "operator." + operator;
    }

    /** How often a leader renews: a third of the TTL. */
    public Duration renewPeriod() {
        return ttl.dividedBy(3);
    }

    /**
     * One acquire or renew step.
     *
     * @return whether this instance leads after the step
     */
    public synchronized boolean tick() {
        if (stopped) {
            return false;
        }
        try {
            return leading ? renew() : acquire();
        } catch (VersionConflictException | NotFoundException lost) {
            // changed or expired under us: another replica may hold it now
            return loseLeadership("lease " + key.id() + " was changed or expired: " + lost.getMessage());
        } catch (RuntimeException e) {
            // the API is unreachable or refused the call: keep leading only until the TTL runs out without a renewal
            if (leading && clock.instant().isBefore(lastRenewed.plus(ttl))) {
                LOG.warn("renewing lease {} failed; still leader until the TTL runs out", key.id(), e);
                return true;
            }
            return loseLeadership("renewing lease " + key.id() + " failed: " + e.getMessage());
        }
    }

    /**
     * Stops this instance from acquiring or renewing, and releases the lease if it is held, so another replica can take over
     * at once. Used on shutdown.
     */
    public synchronized void release() {
        if (leading) {
            try {
                api.delete(key, version);
            } catch (RuntimeException e) {
                LOG.warn("releasing lease {} failed; it expires after its TTL", key.id(), e);
            }
        }
        leading = false;
        stopped = true;
    }

    /**
     * Stops renewing without releasing the lease, as a crashed replica would. The lease expires after its TTL. Used to test
     * failover.
     */
    public synchronized void abandon() {
        leading = false;
        stopped = true;
    }

    /** Whether this instance currently holds the lease, as of its last step. */
    public synchronized boolean isLeading() {
        return leading;
    }

    /** The name of the lease's plan. */
    public String plan() {
        return plan;
    }

    private boolean acquire() {
        Resource current = find();
        if (current == null) {
            return create();
        }
        if (identity.equals(current.body().path("agent").stringValue(null))) {
            // a restart of this identity, or a lease left by a previous step: adopt it and renew
            version = current.version();
            return renew();
        }
        return false; // held by another replica
    }

    private Resource find() {
        try {
            return api.get(key);
        } catch (NotFoundException absent) {
            return null;
        }
    }

    private boolean create() {
        ObjectNode body = JSON.createObjectNode();
        body.put("id", key.id());
        body.put("resourceType", OPERATOR_RESOURCE_TYPE);
        body.put("agent", identity);
        body.put("ttl", ttl.toString());
        try {
            Resource created = api.create(plan, LEASE_TYPE, body);
            return becomeLeader(created.version());
        } catch (AlreadyExistsException raced) {
            return false; // another replica created it first
        }
    }

    private boolean renew() {
        ObjectNode body = JSON.createObjectNode();
        body.put("ttl", ttl.toString());
        Resource renewed = api.patch(key, body, version);
        version = renewed.version();
        lastRenewed = clock.instant();
        return true;
    }

    private boolean becomeLeader(long createdVersion) {
        version = createdVersion;
        leading = true;
        lastRenewed = clock.instant();
        LOG.info("operator {} leader election: {} is now leader", operator, identity);
        return true;
    }

    private boolean loseLeadership(String reason) {
        if (leading) {
            LOG.info("operator {} leader election: {} lost leadership: {}", operator, identity, reason);
        }
        leading = false;
        return false;
    }
}
