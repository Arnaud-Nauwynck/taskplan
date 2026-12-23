package org.taskplan.cli.trace;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import org.taskplan.client.Json;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * Exports finished spans over OTLP/HTTP as JSON to {@code <endpoint>/v1/traces}, with no SDK dependency so that the native
 * CLI stays small. Export is optional: it is enabled only when {@code OTEL_EXPORTER_OTLP_ENDPOINT} (or the traces-specific
 * {@code OTEL_EXPORTER_OTLP_TRACES_ENDPOINT}) is set. A failed export never fails the command: it returns false, and the
 * caller may log it on stderr.
 */
public final class SpanExporter {

    /** Base endpoint of the collector, for example {@code http://localhost:4318}. */
    public static final String ENDPOINT_ENV = "OTEL_EXPORTER_OTLP_ENDPOINT";

    /** Full endpoint of the traces signal, used as is. */
    public static final String TRACES_ENDPOINT_ENV = "OTEL_EXPORTER_OTLP_TRACES_ENDPOINT";

    /** Span kinds of the OTLP enumeration. */
    public static final int KIND_CLIENT = 3;

    public static final int KIND_INTERNAL = 1;

    private static final String TRACES_PATH = "/v1/traces";
    private static final Duration TIMEOUT = Duration.ofSeconds(5);

    /**
     * A finished span.
     *
     * @param name the span name, for example {@code HTTP POST}
     * @param context the context of this span: its trace and span id
     * @param parentSpanId the span id of the parent, or null for a root span
     * @param kind one of the {@code KIND_*} constants
     * @param start when the span started
     * @param end when the span ended
     * @param attributes attributes: an {@link Integer} is exported as an int, anything else as its string form
     * @param error whether the span failed
     */
    public record Span(
            String name,
            TraceContext context,
            String parentSpanId,
            int kind,
            Instant start,
            Instant end,
            Map<String, Object> attributes,
            boolean error) {}

    private final URI endpoint;
    private final HttpClient http;

    SpanExporter(URI endpoint, HttpClient http) {
        this.endpoint = endpoint;
        this.http = http;
    }

    /** An exporter for the endpoint in {@code env}, or empty when no endpoint is configured or it is not a valid URI. */
    public static Optional<SpanExporter> fromEnv(Map<String, String> env) {
        String traces = blankToNull(env.get(TRACES_ENDPOINT_ENV));
        String base = blankToNull(env.get(ENDPOINT_ENV));
        String url;
        if (traces != null) {
            url = traces;
        } else if (base != null) {
            url = stripTrailingSlashes(base) + TRACES_PATH;
        } else {
            return Optional.empty();
        }
        try {
            URI uri = URI.create(url);
            if (uri.getScheme() == null || uri.getHost() == null) {
                return Optional.empty();
            }
            HttpClient http = HttpClient.newBuilder().connectTimeout(TIMEOUT).build();
            return Optional.of(new SpanExporter(uri, http));
        } catch (IllegalArgumentException e) {
            return Optional.empty();
        }
    }

    /** The collector URI spans are posted to. */
    public URI endpoint() {
        return endpoint;
    }

    /**
     * Posts the spans, as one resource named {@code serviceName}.
     *
     * @return true when the collector answered 2xx
     */
    public boolean export(String serviceName, Iterable<Span> spans) {
        String body = toJson(serviceName, spans);
        HttpRequest request = HttpRequest.newBuilder(endpoint)
                .timeout(TIMEOUT)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build();
        try {
            HttpResponse<Void> response = http.send(request, HttpResponse.BodyHandlers.discarding());
            return response.statusCode() / 100 == 2;
        } catch (IOException e) {
            return false;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    /** The OTLP/JSON request body for the spans. */
    static String toJson(String serviceName, Iterable<Span> spans) {
        ObjectNode root = Json.mapper().createObjectNode();
        ArrayNode resourceSpans = root.putArray("resourceSpans");
        ObjectNode resourceSpan = resourceSpans.addObject();
        ObjectNode resource = resourceSpan.putObject("resource");
        addString(resource.putArray("attributes").addObject(), "service.name", serviceName);
        ObjectNode scopeSpan = resourceSpan.putArray("scopeSpans").addObject();
        scopeSpan.putObject("scope").put("name", "org.taskplan");
        ArrayNode array = scopeSpan.putArray("spans");
        for (Span span : spans) {
            ObjectNode node = array.addObject();
            node.put("traceId", span.context().traceId());
            node.put("spanId", span.context().spanId());
            if (span.parentSpanId() != null) {
                node.put("parentSpanId", span.parentSpanId());
            }
            node.put("name", span.name());
            node.put("kind", span.kind());
            node.put("startTimeUnixNano", nanos(span.start()));
            node.put("endTimeUnixNano", nanos(span.end()));
            ArrayNode attributes = node.putArray("attributes");
            span.attributes().forEach((key, value) -> {
                ObjectNode attribute = attributes.addObject();
                if (value instanceof Integer number) {
                    attribute.put("key", key).putObject("value").put("intValue", number);
                } else {
                    addString(attribute, key, String.valueOf(value));
                }
            });
            node.putObject("status").put("code", span.error() ? 2 : 1);
        }
        return root.toString();
    }

    private static void addString(ObjectNode attribute, String key, String value) {
        attribute.put("key", key).putObject("value").put("stringValue", value);
    }

    /** Unix time in nanoseconds, as a string (OTLP/JSON carries 64-bit integers as strings). */
    private static String nanos(Instant instant) {
        return String.valueOf(instant.getEpochSecond() * 1_000_000_000L + instant.getNano());
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value.strip();
    }

    private static String stripTrailingSlashes(String url) {
        String result = url;
        while (result.endsWith("/")) {
            result = result.substring(0, result.length() - 1);
        }
        return result;
    }
}
