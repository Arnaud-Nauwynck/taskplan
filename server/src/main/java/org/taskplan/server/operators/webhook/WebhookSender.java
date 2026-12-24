package org.taskplan.server.operators.webhook;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.InvalidKeyException;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.HexFormat;
import java.util.UUID;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.taskplan.server.core.Event;

/**
 * Posts one change event to a subscriber (PRD.md, D13). Headers: {@code Taskplan-Event} (ADDED, MODIFIED or DELETED),
 * {@code Taskplan-Delivery} (stable across the retries of one event), and {@code Taskplan-Signature}
 * ({@code sha256=<hex HMAC-SHA256 of the body>}, when the subscription has a secret). A 2xx answer is a delivery; anything
 * else, a timeout or a connection error is a failure.
 */
final class WebhookSender {

    /** Timeout of one POST. */
    static final Duration TIMEOUT = Duration.ofSeconds(10);

    static final String EVENT_HEADER = "Taskplan-Event";
    static final String DELIVERY_HEADER = "Taskplan-Delivery";
    static final String SIGNATURE_HEADER = "Taskplan-Signature";

    private final HttpClient http;

    WebhookSender(HttpClient http) {
        this.http = http;
    }

    /**
     * Posts {@code body} for {@code event}.
     *
     * @param subscriptionKey the subscription's type, plan and id, part of the delivery id
     * @param url the subscriber's URL
     * @param secret the HMAC key, or {@code null} for an unsigned delivery
     * @throws IOException when the subscriber did not answer 2xx, or could not be reached
     */
    void send(String subscriptionKey, String url, String secret, Event event, byte[] body) throws IOException {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(url))
                .timeout(TIMEOUT)
                .header("Content-Type", "application/json")
                .header(EVENT_HEADER, event.type().name())
                .header(DELIVERY_HEADER, deliveryId(subscriptionKey, event.version()))
                .POST(HttpRequest.BodyPublishers.ofByteArray(body));
        if (secret != null) {
            request.header(SIGNATURE_HEADER, "sha256=" + sign(secret, body));
        }
        HttpResponse<Void> response;
        try {
            response = http.send(request.build(), HttpResponse.BodyHandlers.discarding());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("delivery interrupted", e);
        }
        if (response.statusCode() < 200 || response.statusCode() > 299) {
            throw new IOException("subscriber answered HTTP " + response.statusCode());
        }
    }

    /** The delivery id of one event: the same for every retry of it, different for every event of a subscription. */
    static String deliveryId(String subscriptionKey, long version) {
        return UUID.nameUUIDFromBytes((subscriptionKey + ":" + version).getBytes(StandardCharsets.UTF_8))
                .toString();
    }

    /** Hex HMAC-SHA256 of {@code body} under {@code secret}. */
    static String sign(String secret, byte[] body) throws IOException {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return HexFormat.of().formatHex(mac.doFinal(body));
        } catch (NoSuchAlgorithmException | InvalidKeyException e) {
            throw new IOException("cannot sign the delivery", e);
        }
    }
}
