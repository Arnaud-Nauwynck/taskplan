package org.taskplan.server.admission;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.time.Duration;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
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
 * <p>Every call has the hook's timeout, which covers the whole reply, and a reply is read up to
 * {@link #MAX_REPLY_BYTES}. A call that fails (timeout, transport error, non-2xx status, a body that is too large or not
 * the contract, or a {@code uid} that does not echo the request) throws, and the registry applies the failure policy. A
 * circuit breaker per hook stops calling a hook that keeps failing: while it is open the call is refused at once.
 */
final class WebhookClient {

    /** Consecutive failures that open a hook's circuit. */
    static final int FAILURE_THRESHOLD = 5;

    /** How long an open circuit refuses calls before one probe is let through. */
    static final Duration OPEN_FOR = Duration.ofSeconds(30);

    /** Largest reply that is read; room for a patch that rewrites a resource body of the maximum size. */
    static final int MAX_REPLY_BYTES = 2 * 1024 * 1024;

    /** Trust settings whose HTTP client is kept; the least recently used one is dropped beyond this. */
    static final int MAX_CLIENTS = 64;

    /** Circuit breakers kept; the least recently used one is dropped beyond this. */
    static final int MAX_BREAKERS = 1024;

    private static final JsonMapper JSON = JsonMapper.builder().build();

    // a dropped client is not closed: a call may still be using it, and it stops once it is unreachable
    private final Map<String, HttpClient> clients = leastRecentlyUsed(MAX_CLIENTS);
    private final Map<String, CircuitBreaker> breakers = leastRecentlyUsed(MAX_BREAKERS);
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
        boolean answered = false;
        try {
            AdmissionResponse response = send(config, request);
            answered = true;
            return response;
        } finally {
            // whatever was thrown, errors included: a probe without an outcome would leave the breaker half-open
            if (answered) {
                breaker.recordSuccess();
            } else {
                breaker.recordFailure();
            }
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
        HttpResponse<byte[]> reply = exchange(clientFor(config), http, config.timeout());
        if (reply.statusCode() < 200 || reply.statusCode() > 299) {
            throw new IllegalStateException("webhook answered HTTP " + reply.statusCode());
        }
        return decode(reply.body(), request.uid());
    }

    /**
     * Sends the request and reads the reply within {@code timeout}. The timeout of the request itself ends with the reply
     * headers, so a hook that sends its body slowly is cut off here.
     */
    private static HttpResponse<byte[]> exchange(HttpClient client, HttpRequest request, Duration timeout) {
        CompletableFuture<HttpResponse<byte[]>> pending =
                client.sendAsync(request, info -> new CappedBody(MAX_REPLY_BYTES));
        try {
            return pending.get(timeout.toNanos(), TimeUnit.NANOSECONDS);
        } catch (TimeoutException late) {
            pending.cancel(true);
            HttpTimeoutException cause = new HttpTimeoutException("no complete answer within " + timeout);
            throw new IllegalStateException("webhook call failed: " + cause, cause);
        } catch (ExecutionException failed) {
            throw new IllegalStateException("webhook call failed: " + failed.getCause(), failed.getCause());
        } catch (InterruptedException interrupted) {
            pending.cancel(true);
            Thread.currentThread().interrupt();
            throw new IllegalStateException("webhook call interrupted", interrupted);
        }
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

    private static <V> Map<String, V> leastRecentlyUsed(int capacity) {
        return Collections.synchronizedMap(new LinkedHashMap<String, V>(16, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<String, V> eldest) {
                return size() > capacity;
            }
        });
    }

    private static String textOf(JsonNode node) {
        return node == null || node.isNull() ? null : node.asString();
    }

    /** Collects a reply body, and gives up on one that grows past {@code limit} bytes. */
    private static final class CappedBody implements HttpResponse.BodySubscriber<byte[]> {
        private final int limit;
        private final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        private final CompletableFuture<byte[]> body = new CompletableFuture<>();
        private Flow.Subscription subscription;

        CappedBody(int limit) {
            this.limit = limit;
        }

        @Override
        public CompletionStage<byte[]> getBody() {
            return body;
        }

        @Override
        public void onSubscribe(Flow.Subscription granted) {
            subscription = granted;
            granted.request(Long.MAX_VALUE);
        }

        @Override
        public void onNext(List<ByteBuffer> buffers) {
            for (ByteBuffer buffer : buffers) {
                if (body.isDone()) {
                    return;
                }
                if (buffer.remaining() > limit - bytes.size()) {
                    subscription.cancel();
                    body.completeExceptionally(new IOException("webhook answer is larger than " + limit + " bytes"));
                    return;
                }
                byte[] chunk = new byte[buffer.remaining()];
                buffer.get(chunk);
                bytes.writeBytes(chunk);
            }
        }

        @Override
        public void onError(Throwable failure) {
            body.completeExceptionally(failure);
        }

        @Override
        public void onComplete() {
            body.complete(bytes.toByteArray());
        }
    }

    @FunctionalInterface
    private interface CircuitBreakerFactory {
        CircuitBreaker create();
    }
}
