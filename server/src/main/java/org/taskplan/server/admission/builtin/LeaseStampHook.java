package org.taskplan.server.admission.builtin;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.Objects;
import org.taskplan.server.admission.AdmissionHook;
import org.taskplan.server.admission.AdmissionRequest;
import org.taskplan.server.admission.AdmissionResponse;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * Built-in hook {@code lease-stamp} (PRD.md, Built-in type: lease): a mutating hook on {@code lease} writes that sets the
 * server-owned parts of a claim. On create it sets {@code holder} to the principal of the request and {@code acquiredTime};
 * on every write it sets {@code renewTime} and {@code expireTime} = server now + the requested {@code ttl}, capped at the
 * maximum (the default when the lease has none). On an update the holder and {@code acquiredTime} of the stored lease are
 * kept, so a write can never hand a lease to someone else: a patch that changes or removes {@code holder}, or a replace
 * that names another one, is rejected with 422 (a replace may leave it out). A client's {@code expireTime} is overwritten, so only the server
 * clock decides when a lease ends. A {@code ttl} that is not a positive ISO 8601 duration is rejected with 422.
 */
public final class LeaseStampHook implements AdmissionHook {

    /** Name the resource naming this hook uses ({@code builtin: lease-stamp}). */
    public static final String NAME = "lease-stamp";

    /** Type this hook applies to. */
    static final String LEASE_TYPE = "lease";

    private final Clock clock;
    private final Duration defaultTtl;
    private final Duration maxTtl;

    /**
     * @param clock the server clock: the only time source of a lease
     * @param defaultTtl lifetime of a lease that requests none
     * @param maxTtl upper bound of any requested lifetime
     */
    public LeaseStampHook(Clock clock, Duration defaultTtl, Duration maxTtl) {
        this.clock = clock;
        this.defaultTtl = defaultTtl;
        this.maxTtl = maxTtl;
    }

    @Override
    public String name() {
        return NAME;
    }

    @Override
    public Phase phase() {
        return Phase.MUTATING;
    }

    @Override
    public AdmissionResponse review(AdmissionRequest request) {
        if (!LEASE_TYPE.equals(request.type()) || request.object() == null) {
            return AdmissionResponse.allow();
        }
        Duration ttl;
        try {
            ttl = effectiveTtl(request.object().get("ttl"));
        } catch (IllegalArgumentException e) {
            return AdmissionResponse.deny(422, e.getMessage());
        }
        Instant now = clock.instant();
        ArrayNode patch = JSON.createArrayNode();
        ObjectNode old = request.oldObject();
        if (old == null) {
            set(patch, "holder", request.user());
            set(patch, "acquiredTime", now.toString());
        } else {
            // the holder and the acquisition of a stored lease never change through a write
            JsonNode holder = old.get("holder");
            JsonNode requested = request.object().get("holder");
            boolean omitted = requested == null && request.verb() == AdmissionRequest.Verb.REPLACE;
            if (!omitted && !Objects.equals(requested, holder)) {
                return AdmissionResponse.deny(422, "field 'holder' of a lease is immutable");
            }
            JsonNode acquired = old.get("acquiredTime");
            if (holder != null) {
                set(patch, "holder", holder);
            }
            if (acquired != null) {
                set(patch, "acquiredTime", acquired);
            }
        }
        set(patch, "renewTime", now.toString());
        set(patch, "expireTime", now.plus(ttl).toString());
        return AdmissionResponse.allow(patch);
    }

    /** The lifetime a write asks for: its {@code ttl}, the default when absent, never above the maximum. */
    Duration effectiveTtl(JsonNode ttlNode) {
        if (ttlNode == null || ttlNode.isNull()) {
            return defaultTtl;
        }
        if (!ttlNode.isString()) {
            throw new IllegalArgumentException("lease ttl must be an ISO 8601 duration string");
        }
        Duration requested;
        try {
            requested = Duration.parse(ttlNode.stringValue());
        } catch (DateTimeParseException e) {
            throw new IllegalArgumentException("lease ttl '" + ttlNode.stringValue() + "' is not an ISO 8601 duration");
        }
        if (requested.isNegative() || requested.isZero()) {
            throw new IllegalArgumentException("lease ttl must be positive");
        }
        return requested.compareTo(maxTtl) > 0 ? maxTtl : requested;
    }

    private static void set(ArrayNode patch, String field, String value) {
        ObjectNode op = patch.addObject();
        op.put("op", "add");
        op.put("path", "/" + field);
        op.put("value", value);
    }

    private static void set(ArrayNode patch, String field, JsonNode value) {
        ObjectNode op = patch.addObject();
        op.put("op", "add");
        op.put("path", "/" + field);
        op.set("value", value);
    }

    private static final JsonMapper JSON = JsonMapper.builder().build();
}
