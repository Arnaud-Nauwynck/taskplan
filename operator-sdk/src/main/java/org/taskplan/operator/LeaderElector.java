package org.taskplan.operator;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;
import org.taskplan.client.Json;
import org.taskplan.client.api.ApiClient;
import org.taskplan.client.api.ApiException;
import org.taskplan.client.model.Resource;
import tools.jackson.databind.node.ObjectNode;

/**
 * Leader election for one operator through a {@code lease} resource named {@code operator.<name>} in the root plan (PRD.md,
 * Operators; PRD-technical.md, Built-in operators), so only one replica runs the operator at a time:
 *
 * <ul>
 *   <li>Acquire: create the lease. A 409 means another holder has an unexpired lease; the lease is absent once expired, so
 *       a create on its key takes it over.
 *   <li>Renew: every {@code ttl / 3}, merge-patch its {@code ttl} with {@code If-Match} on the version of the last write. A
 *       409 or 404 means the lease was taken over (or deleted): leadership is lost.
 *   <li>Lose on silence: if renewals keep failing for a whole {@code ttl} after the last successful one, leadership is lost
 *       even without a refusal, because the server may already have expired the lease.
 *   <li>Release on {@link #close}: the lease is deleted, so a follower takes over without waiting for the expiry.
 * </ul>
 *
 * <p>Only server time counts: the server stamps {@code expireTime}, and this class only uses the local clock, conservatively,
 * to give up leadership. The lease holder is the principal of the token, so a restarted replica with the same principal
 * still waits for its previous lease to expire.
 *
 * <p>The elector runs one virtual thread; {@link #tick} is the step it repeats, and tests drive it directly.
 */
public final class LeaderElector implements AutoCloseable {

    private static final System.Logger LOG = System.getLogger(LeaderElector.class.getName());

    /** The resource type of the leader leases. */
    static final String LEASE_TYPE = "lease";

    /** The plan the leader leases live in: the root plan, visible server-wide. */
    public static final String ROOT_PLAN = "root";

    /** The {@code resourceType} of the leases of operators. */
    static final String RESOURCE_TYPE = "operator";

    /** The name prefix of the leases of operators. */
    static final String LEASE_PREFIX = "operator.";

    /** Receives the leadership changes. Called on the elector's thread, so it must not block for long. */
    public interface Listener {
        /** This replica became the leader: start reconciling. */
        void startedLeading();

        /** This replica stopped being the leader: stop reconciling. */
        void stoppedLeading();
    }

    private final ApiClient api;
    private final String operator;
    private final String leaseId;
    private final Duration ttl;
    private final Clock clock;
    private final Listener listener;
    private final AtomicBoolean leading = new AtomicBoolean();
    private final AtomicBoolean stopped = new AtomicBoolean();
    private Thread thread; // guarded by this
    // the state of the lease while leading; only the elector thread (or the caller of tick) touches them
    private Long leaseVersion;
    private Instant lastRenewal;

    /**
     * @param api the client, with a principal allowed to create, patch and delete {@code lease} in the root plan, and holding
     *     {@code lead-operator} on {@code lease}
     * @param operator the operator name; the lease is {@code operator.<operator>}
     * @param ttl the lease lifetime; renewals run every {@code ttl / 3}
     * @param clock the local clock, used only for the give-up rule
     * @param listener receives the changes of leadership
     */
    public LeaderElector(ApiClient api, String operator, Duration ttl, Clock clock, Listener listener) {
        this.api = Objects.requireNonNull(api, "api");
        if (operator == null || operator.isBlank()) {
            throw new IllegalArgumentException("operator name must not be blank");
        }
        if (ttl == null || ttl.isNegative() || ttl.isZero()) {
            throw new IllegalArgumentException("ttl must be positive");
        }
        this.operator = operator;
        this.leaseId = LEASE_PREFIX + operator;
        this.ttl = ttl;
        this.clock = Objects.requireNonNull(clock, "clock");
        this.listener = Objects.requireNonNull(listener, "listener");
    }

    /** The id of the leader lease of {@code operator}, for example {@code operator.scheduler}. */
    public static String leaseId(String operator) {
        return LEASE_PREFIX + operator;
    }

    /** The operator name this elector competes for. */
    public String operator() {
        return operator;
    }

    /** Whether this replica currently holds the lease. */
    public boolean isLeader() {
        return leading.get();
    }

    /** Starts the election on a virtual thread. */
    public synchronized void start() {
        if (thread != null || stopped.get()) {
            throw new IllegalStateException("leader elector already started or closed");
        }
        long period = renewPeriod().toMillis();
        thread = Thread.ofVirtual().name("leader-" + operator).start(() -> {
            while (!stopped.get()) {
                tick();
                try {
                    Thread.sleep(period);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        });
    }

    /**
     * One step of the election: take or renew the lease, and report a change of leadership. Never throws for a refused or
     * failed request: it is logged as a failed step.
     */
    void tick() {
        Instant sentAt = clock.instant();
        if (!leading.get()) {
            tryAcquire(sentAt);
        } else {
            tryRenew(sentAt);
        }
    }

    private void tryAcquire(Instant sentAt) {
        Resource created;
        try {
            created = api.create(ROOT_PLAN, LEASE_TYPE, leaseBody());
        } catch (ApiException e) {
            if (e.status() != 409) {
                LOG.log(System.Logger.Level.WARNING, "leader election of {0}: {1}", operator, e.getMessage());
            }
            // 409: another holder has an unexpired lease; wait for it to expire or be released
            return;
        } catch (RuntimeException e) {
            LOG.log(System.Logger.Level.WARNING, "leader election of " + operator + " failed", e);
            return;
        }
        leaseVersion = created.version();
        lastRenewal = sentAt;
        if (leading.compareAndSet(false, true)) {
            listener.startedLeading();
        }
    }

    private void tryRenew(Instant sentAt) {
        ObjectNode patch = Json.mapper().createObjectNode();
        patch.put("ttl", ttl.toString());
        try {
            Resource renewed = api.patch(ROOT_PLAN, LEASE_TYPE, leaseId, patch, leaseVersion);
            leaseVersion = renewed.version();
            lastRenewal = sentAt;
        } catch (ApiException e) {
            if (e.status() == 409 || e.status() == 404) {
                // taken over, or deleted by an admin: another replica may now lead
                loseLeadership("the lease was taken over (" + e.status() + ")");
            } else {
                giveUpIfSilentTooLong(e.getMessage());
            }
        } catch (RuntimeException e) {
            giveUpIfSilentTooLong(e.getMessage());
        }
    }

    /** A failed renewal keeps leadership until one full ttl passed since the last successful one. */
    private void giveUpIfSilentTooLong(String reason) {
        if (!clock.instant().isBefore(lastRenewal.plus(ttl))) {
            loseLeadership("no renewal for a whole ttl (" + reason + ")");
        }
    }

    private void loseLeadership(String reason) {
        leaseVersion = null;
        lastRenewal = null;
        if (leading.compareAndSet(true, false)) {
            LOG.log(System.Logger.Level.WARNING, "operator {0} stops leading: {1}", operator, reason);
            listener.stoppedLeading();
        }
    }

    /** Stops the election, and releases the lease when this replica holds it. Calling it again is harmless. */
    @Override
    public void close() {
        stopped.set(true);
        Thread current;
        synchronized (this) {
            current = thread;
        }
        if (current != null) {
            current.interrupt();
            try {
                current.join();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        if (leading.get()) {
            Long version = leaseVersion;
            loseLeadership("closed");
            try {
                api.delete(ROOT_PLAN, LEASE_TYPE, leaseId, version);
            } catch (RuntimeException e) {
                // best effort: the lease expires on its own
                LOG.log(System.Logger.Level.WARNING, "could not release lease of " + operator, e);
            }
        }
    }

    /** Renewals run every third of the ttl, so two missed renewals still leave the lease alive. */
    Duration renewPeriod() {
        return ttl.dividedBy(3);
    }

    private ObjectNode leaseBody() {
        ObjectNode body = Json.mapper().createObjectNode();
        body.put("id", leaseId);
        body.put("resourceType", RESOURCE_TYPE);
        body.put("ttl", ttl.toString());
        return body;
    }
}
