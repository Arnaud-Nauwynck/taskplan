package org.taskplan.server.operators.webhook;

import org.taskplan.server.core.Resource;
import tools.jackson.databind.node.ObjectNode;

/**
 * The {@code webhook-subscription} type (PRD.md, D13): the secret is write-only. The stored body keeps the plain secret, which
 * the dispatcher needs to sign each delivery; every response and watch event shows {@code secretSet} instead.
 */
public final class WebhookSubscriptions {

    /** The resource type. */
    public static final String TYPE = "webhook-subscription";

    /** The write-only member holding the HMAC key. */
    public static final String SECRET_FIELD = "secret";

    /** The response-only member that tells whether a secret is set. */
    public static final String SECRET_SET_FIELD = "secretSet";

    private WebhookSubscriptions() {}

    /**
     * The response form of a resource: a subscription without its {@code secret}, with {@code secretSet}; anything else
     * unchanged. Use it on every response and watch event that carries a stored resource.
     */
    public static Resource redact(Resource resource) {
        if (!TYPE.equals(resource.type())) {
            return resource;
        }
        ObjectNode body = resource.body().deepCopy();
        boolean secretSet = body.hasNonNull(SECRET_FIELD);
        body.remove(SECRET_FIELD);
        body.put(SECRET_SET_FIELD, secretSet);
        return new Resource(
                resource.type(),
                resource.plan(),
                resource.id(),
                resource.version(),
                resource.createdTime(),
                resource.updatedTime(),
                resource.createdBy(),
                resource.updatedBy(),
                resource.labels(),
                resource.expireTime(),
                body);
    }

    /**
     * Keeps the stored secret when a replace does not carry one, so a replace without the secret does not clear it (the
     * replace body is the client's; {@code secretSet} is server-owned and dropped).
     */
    public static void keepSecret(Resource current, ObjectNode replacement) {
        replacement.remove(SECRET_SET_FIELD);
        if (!replacement.hasNonNull(SECRET_FIELD) && current.body().hasNonNull(SECRET_FIELD)) {
            replacement.set(SECRET_FIELD, current.body().get(SECRET_FIELD));
        }
    }
}
