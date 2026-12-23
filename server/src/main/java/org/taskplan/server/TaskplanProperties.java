package org.taskplan.server;

import java.nio.file.Path;
import java.time.Duration;
import java.time.ZoneId;
import java.util.Map;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * Server settings under the {@code taskplan.*} prefix.
 *
 * @param dataDir directory of the file storage backend (event log and snapshots)
 * @param ids id generation settings
 * @param watch watch stream settings
 * @param admission admission hook settings
 * @param security authentication settings
 * @param oidc OpenID Connect settings for human users
 * @param lease lease (claim) settings
 * @param rateLimit API rate limits per principal
 */
@ConfigurationProperties("taskplan")
public record TaskplanProperties(
        @DefaultValue(".taskplan-data") Path dataDir,
        @DefaultValue Ids ids,
        @DefaultValue Watch watch,
        @DefaultValue Admission admission,
        @DefaultValue Security security,
        @DefaultValue Oidc oidc,
        @DefaultValue Lease lease,
        @DefaultValue RateLimit rateLimit) {

    /**
     * OpenID Connect settings (PRD.md, Identity). When {@code issuerUri} is set, bearer tokens that are neither API keys nor
     * the bootstrap admin token are validated as JWT access tokens of that issuer.
     *
     * @param issuerUri issuer URI of the provider (Entra ID, Keycloak, ...); its discovery document gives the JWKS
     * @param audience value the token's {@code aud} claim must contain; required when {@code issuerUri} is set
     * @param clientId public client id the UI logs in with, served at {@code GET /api/v1/info}
     * @param groupsClaim claim holding the user's groups, a string list or a single string
     * @param usernameClaim claim holding the user name; {@code sub} is used when it is absent or blank
     */
    public record Oidc(
            String issuerUri,
            String audience,
            String clientId,
            @DefaultValue("groups") String groupsClaim,
            @DefaultValue("preferred_username") String usernameClaim) {

        public Oidc {
            if (groupsClaim == null || groupsClaim.isBlank()) {
                throw new IllegalArgumentException("taskplan.oidc.groups-claim must not be blank");
            }
            if (usernameClaim == null || usernameClaim.isBlank()) {
                throw new IllegalArgumentException("taskplan.oidc.username-claim must not be blank");
            }
            // The fields are not assigned yet inside a compact constructor, so test the parameters, not enabled().
            if (issuerUri != null && !issuerUri.isBlank() && (audience == null || audience.isBlank())) {
                throw new IllegalArgumentException(
                        "taskplan.oidc.audience is required when taskplan.oidc.issuer-uri is set");
            }
        }

        /** Whether bearer tokens are validated against an OpenID Connect issuer. */
        public boolean enabled() {
            return issuerUri != null && !issuerUri.isBlank();
        }
    }

    /**
     * Lease settings (PRD.md, Built-in type: lease). The server computes {@code expireTime} from the requested {@code ttl},
     * capped at {@code maxTtl}, on server time only.
     *
     * @param defaultTtl lifetime of a lease that does not request one
     * @param maxTtl upper bound of any requested lifetime
     */
    public record Lease(
            @DefaultValue("PT30M") Duration defaultTtl,
            @DefaultValue("PT24H") Duration maxTtl) {

        public Lease {
            if (defaultTtl == null || defaultTtl.isNegative() || defaultTtl.isZero()) {
                throw new IllegalArgumentException("taskplan.lease.default-ttl must be positive");
            }
            if (maxTtl == null || maxTtl.compareTo(defaultTtl) < 0) {
                throw new IllegalArgumentException("taskplan.lease.max-ttl must be at least the default ttl");
            }
        }
    }

    /**
     * Day-based id settings (PRD.md, Id scheme).
     *
     * @param timezone IANA zone whose current date is the day part of new ids
     */
    public record Ids(@DefaultValue("UTC") ZoneId timezone) {}

    /**
     * Authentication settings (PRD.md, Identity).
     *
     * @param noAuth dev mode: every request authenticates as {@code user:dev}; allowed only when {@code server.address} is a
     *     loopback address
     * @param bootstrapToken fixed bootstrap admin token, for automation and tests; when unset a token is generated on the
     *     first start and printed once
     */
    public record Security(@DefaultValue("false") boolean noAuth, String bootstrapToken) {}

    /**
     * Admission hook settings (PRD-technical.md, Expression hooks).
     *
     * @param cel settings of the CEL expression hooks
     */
    public record Admission(@DefaultValue Cel cel) {

        /**
         * CEL settings.
         *
         * @param costLimit evaluation steps one expression evaluation may take before it is stopped; its hook's
         *     failurePolicy then applies
         */
        public record Cel(@DefaultValue("10000") long costLimit) {

            public Cel {
                if (costLimit < 1) {
                    throw new IllegalArgumentException("taskplan.admission.cel.cost-limit must be positive");
                }
            }
        }
    }

    /**
     * Watch settings (PRD-technical.md, Watch implementation).
     *
     * @param ringCapacity recent events kept in memory to serve resumes without reading the event log
     * @param queueCapacity events a watch may fall behind before it is closed as a slow consumer
     * @param heartbeat how long a stream stays silent before a bookmark or heartbeat is written
     * @param timeout longest life of a stream, and its default; the client then reconnects from its last revision
     */
    public record Watch(
            @DefaultValue("10000") int ringCapacity,
            @DefaultValue("1024") int queueCapacity,
            @DefaultValue("15s") Duration heartbeat,
            @DefaultValue("1h") Duration timeout) {

        public Watch {
            if (ringCapacity < 1 || queueCapacity < 1) {
                throw new IllegalArgumentException("taskplan.watch capacities must be positive");
            }
            if (!heartbeat.isPositive() || !timeout.isPositive()) {
                throw new IllegalArgumentException("taskplan.watch durations must be positive");
            }
        }
    }

    /**
     * API rate limits (PRD.md, API rate limits). Every principal has a write bucket and a read bucket; a request over its
     * bucket gets 429 with {@code Retry-After}. The health and metrics endpoints are not limited.
     *
     * <p>A principal listed in {@code principals} takes that class; otherwise a human ({@code user:}) is {@link
     * PrincipalClass#HUMAN} and a service account is {@link PrincipalClass#AGENT}.
     *
     * @param enabled whether limits are enforced
     * @param agent limits of agents and service accounts (the default class)
     * @param operator limits of operators and runners
     * @param human limits of human sessions (UI and CLI)
     * @param principals class overrides keyed by principal string, e.g. {@code service-account:runner-1: operator}
     * @param watchesPerPrincipal watch streams one principal may hold open at the same time
     */
    public record RateLimit(
            @DefaultValue("true") boolean enabled,
            Limits agent,
            Limits operator,
            Limits human,
            Map<String, PrincipalClass> principals,
            @DefaultValue("20") int watchesPerPrincipal) {

        /** The class of a principal, which decides its limits. */
        public enum PrincipalClass {
            AGENT,
            OPERATOR,
            HUMAN
        }

        /**
         * A write bucket and a read bucket. A bucket refills at {@code perSecond} tokens and holds at most {@code burst}.
         * Unset values take the defaults of the class they are given for.
         *
         * @param writesPerSecond sustained writes (POST, PUT, PATCH, DELETE) per second
         * @param writesBurst writes allowed at once after a quiet period
         * @param readsPerSecond sustained reads (GET, HEAD, OPTIONS) per second
         * @param readsBurst reads allowed at once after a quiet period
         */
        public record Limits(Double writesPerSecond, Integer writesBurst, Double readsPerSecond, Integer readsBurst) {

            /** Defaults of an agent or service account. */
            public static final Limits AGENT_DEFAULT = new Limits(10.0, 50, 50.0, 200);

            /** Defaults of an operator or runner. */
            public static final Limits OPERATOR_DEFAULT = new Limits(50.0, 200, 200.0, 500);

            /** Defaults of a human session. */
            public static final Limits HUMAN_DEFAULT = new Limits(5.0, 30, 20.0, 100);

            public Limits {
                writesPerSecond = writesPerSecond == null ? AGENT_DEFAULT.writesPerSecond() : writesPerSecond;
                writesBurst = writesBurst == null ? AGENT_DEFAULT.writesBurst() : writesBurst;
                readsPerSecond = readsPerSecond == null ? AGENT_DEFAULT.readsPerSecond() : readsPerSecond;
                readsBurst = readsBurst == null ? AGENT_DEFAULT.readsBurst() : readsBurst;
                if (writesPerSecond <= 0 || readsPerSecond <= 0) {
                    throw new IllegalArgumentException("taskplan.rate-limit rates must be positive");
                }
                if (writesBurst < 1 || readsBurst < 1) {
                    throw new IllegalArgumentException("taskplan.rate-limit bursts must be at least 1");
                }
            }
        }

        public RateLimit {
            agent = agent == null ? Limits.AGENT_DEFAULT : agent;
            operator = operator == null ? Limits.OPERATOR_DEFAULT : operator;
            human = human == null ? Limits.HUMAN_DEFAULT : human;
            principals = principals == null ? Map.of() : Map.copyOf(principals);
            if (watchesPerPrincipal < 1) {
                throw new IllegalArgumentException("taskplan.rate-limit.watches-per-principal must be positive");
            }
        }

        /** The limits of a principal class. */
        public Limits limitsFor(PrincipalClass principalClass) {
            return switch (principalClass) {
                case AGENT -> agent;
                case OPERATOR -> operator;
                case HUMAN -> human;
            };
        }
    }
}
