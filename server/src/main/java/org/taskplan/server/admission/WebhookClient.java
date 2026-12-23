package org.taskplan.server.admission;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.time.Duration;
import java.util.Collection;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;
import org.taskplan.server.core.ApiExceptions.InvalidException;
import org.taskplan.server.core.SecretFields;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * Calls the {@code webhook} hooks (PRD.md, Admission hooks, Webhook contract). The request is
 * {@code {uid, verb, type, plan, id, user, object, oldObject, dryRun}}; the response is
 * {@code {uid, allowed, code, message, patch}}, where {@code patch} is an RFC 6902 array for mutating hooks.
 *
 * <p>Every call has the hook's timeout. A call that fails (timeout, transport error, non-2xx status, a body that is not
 * the contract, or a {@code uid} that does not echo the request) throws, and the registry applies the failure policy. A
 * circuit breaker per hook stops calling a hook that keeps failing: while it is open the call is refused at once.
 */
final class WebhookClient {

    /** Consecutive failures that open a hook's circuit. */
    static final int FAILURE_THRESHOLD = 5;

    /** How long an open circuit refuses calls before one probe is let through. */
    static final Duration OPEN_FOR = Duration.ofSeconds(30);

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final Map<String, HttpClient> clients = new ConcurrentHashMap<>();
    private final Map<String, CircuitBreaker> breakers = new ConcurrentHashMap<>();
    private final CircuitBreakerFactory breakerFactory;

    WebhookClient() {
        this(System::nanoTime);
    }

    /** @param nanoTime monotonic clock of the circuit breakers, injectable for tests */
    WebhookClient(LongSupplier nanoTime) {
        this.breakerFactory = () -> new CircuitBreaker(FAILURE_THRESHOLD, OPEN_FOR, nanoTime);
    }

    /** Builds the HTTP client of a hook's trust settings now, so a bad {@code caBundle} is refused when written. */
    void prepare(WebhookConfig config) {
        clientFor(config);
    }

    /**
     * Calls one webhook.
     *
     * @param hook the hook's name, which keys its circuit breaker
     * @throws IllegalStateException when the call fails in any way, or the circuit is open
     */
    AdmissionResponse call(String hook, WebhookConfig config, AdmissionRequest request) {
        CircuitBreaker breaker = breakers.computeIfAbsent(hook + " " + config.url(), k -> breakerFactory.create());
        if (!breaker.tryAcquire()) {
            throw new IllegalStateException("circuit open after repeated failures; calls are refused for a while");
        }
        try {
            AdmissionResponse response = send(config, request);
            breaker.recordSuccess();
            return response;
        } catch (RuntimeException failure) {
            breaker.recordFailure();
            throw failure;
        }
    }

    private AdmissionResponse send(WebhookConfig config, AdmissionRequest request) {
        byte[] body = JSON.writeValueAsBytes(requestBody(request));
        HttpRequest http = HttpRequest.newBuilder(config.url())
                .timeout(config.timeout())
                .header("Content-Type", "application/json")
                .header("Accept", "application/json")
                .POST(HttpRequest.BodyPublishers.ofByteArray(body))
                .build();
        HttpResponse<byte[]> reply;
        try {
            reply = clientFor(config).send(http, HttpResponse.BodyHandlers.ofByteArray());
        } catch (IOException transport) {
            throw new IllegalStateException("webhook call failed: " + transport, transport);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("webhook call interrupted", interrupted);
        }
        if (reply.statusCode() < 200 || reply.statusCode() > 299) {
            throw new IllegalStateException("webhook answered HTTP " + reply.statusCode());
        }
        return decode(reply.body(), request.uid());
    }

    /** The request body of the webhook contract; secret fields are left out ({@link SecretFields}). */
    static ObjectNode requestBody(AdmissionRequest request) {
        ObjectNode body = JSON.createObjectNode();
        body.put("uid", request.uid());
        body.put("verb", wireVerb(request.verb()));
        body.put("type", request.type());
        body.put("plan", request.plan());
        body.put("id", request.id());
        body.put("user", request.user());
        if (request.object() == null) {
            body.putNull("object");
        } else {
            body.set("object", SecretFields.redact(request.type(), request.object()));
        }
        if (request.oldObject() == null) {
            body.putNull("oldObject");
        } else {
            body.set("oldObject", SecretFields.redact(request.type(), request.oldObject()));
        }
        body.put("dryRun", request.dryRun());
        return body;
    }

    /** The verb as the webhook sees it: the names of {@code match.verbs}, where update is a replace. */
    static String wireVerb(AdmissionRequest.Verb verb) {
        return switch (verb) {
            case CREATE -> "create";
            case REPLACE -> "update";
            case PATCH -> "patch";
            case DELETE -> "delete";
        };
    }

    /**
     * Reads a response body.
     *
     * @throws IllegalStateException when the body is not the contract or its uid does not echo the request
     */
    static AdmissionResponse decode(byte[] bytes, String requestUid) {
        JsonNode root;
        try {
            root = JSON.readTree(bytes);
        } catch (RuntimeException notJson) {
            throw new IllegalStateException("webhook answer is not JSON", notJson);
        }
        if (root == null || !root.isObject()) {
            throw new IllegalStateException("webhook answer is not an object");
        }
        JsonNode uid = root.get("uid");
        if (uid == null || !uid.isString() || !requestUid.equals(uid.asString())) {
            throw new IllegalStateException("webhook answer uid does not echo the request uid");
        }
        JsonNode allowed = root.get("allowed");
        if (allowed == null || !allowed.isBoolean()) {
            throw new IllegalStateException("webhook answer has no boolean allowed");
        }
        String message = textOf(root.get("message"));
        if (allowed.asBoolean()) {
            JsonNode patch = root.get("patch");
            if (patch == null || patch.isNull()) {
                return AdmissionResponse.allow();
            }
            if (!patch.isArray()) {
                throw new IllegalStateException("webhook patch is not a JSON Patch array");
            }
            return AdmissionResponse.allow((ArrayNode) patch);
        }
        JsonNode codeNode = root.get("code");
        int code = codeNode == null || codeNode.isNull() ? AdmissionResponse.DEFAULT_DENY_CODE : codeNode.asInt();
        if (code < 400 || code > 599) {
            throw new IllegalStateException("webhook rejection has status " + code + ", not an error status");
        }
        return AdmissionResponse.deny(code, message == null ? "rejected" : message);
    }

    private HttpClient clientFor(WebhookConfig config) {
        String key = config.caBundle() == null ? "" : config.caBundle();
        return clients.computeIfAbsent(key, k -> {
            HttpClient.Builder builder = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER);
            if (config.caBundle() != null) {
                builder.sslContext(trustOf(config.caBundle()));
            }
            return builder.build();
        });
    }

    /** An SSL context that trusts exactly the certificates of a PEM bundle. */
    static SSLContext trustOf(String pem) {
        Collection<? extends Certificate> certificates;
        try {
            certificates = CertificateFactory.getInstance("X.509")
                    .generateCertificates(new ByteArrayInputStream(pem.getBytes(StandardCharsets.US_ASCII)));
        } catch (GeneralSecurityException | IllegalArgumentException unreadable) {
            throw new InvalidException("webhook caBundle is not a PEM certificate bundle");
        }
        if (certificates.isEmpty()) {
            throw new InvalidException("webhook caBundle holds no certificate");
        }
        try {
            KeyStore store = KeyStore.getInstance(KeyStore.getDefaultType());
            store.load(null, null);
            int index = 0;
            for (Certificate certificate : certificates) {
                store.setCertificateEntry("ca-" + index++, certificate);
            }
            TrustManagerFactory trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
            trust.init(store);
            SSLContext context = SSLContext.getInstance("TLS");
            context.init(null, trust.getTrustManagers(), null);
            return context;
        } catch (GeneralSecurityException | IOException failure) {
            throw new InvalidException("webhook caBundle cannot be used: " + failure.getMessage());
        }
    }

    private static String textOf(JsonNode node) {
        return node == null || node.isNull() ? null : node.asString();
    }

    @FunctionalInterface
    private interface CircuitBreakerFactory {
        CircuitBreaker create();
    }
}
