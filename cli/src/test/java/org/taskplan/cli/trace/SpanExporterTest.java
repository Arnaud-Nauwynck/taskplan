package org.taskplan.cli.trace;

import static org.assertj.core.api.Assertions.assertThat;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.taskplan.cli.trace.SpanExporter.Span;
import org.taskplan.client.Json;
import tools.jackson.databind.JsonNode;

@Timeout(60)
class SpanExporterTest {

    private static final TraceContext CONTEXT =
            TraceContext.parse("00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01");

    @Test
    void noExporterWithoutEndpoint() {
        assertThat(SpanExporter.fromEnv(Map.of())).isEmpty();
        assertThat(SpanExporter.fromEnv(Map.of("OTEL_EXPORTER_OTLP_ENDPOINT", "  ")))
                .isEmpty();
        assertThat(SpanExporter.fromEnv(Map.of("OTEL_EXPORTER_OTLP_ENDPOINT", "not a uri")))
                .isEmpty();
    }

    @Test
    void baseEndpointGetsTheTracesPath() {
        Optional<SpanExporter> exporter =
                SpanExporter.fromEnv(Map.of("OTEL_EXPORTER_OTLP_ENDPOINT", "http://collector:4318/"));

        assertThat(exporter).isPresent();
        assertThat(exporter.get().endpoint()).isEqualTo(URI.create("http://collector:4318/v1/traces"));
    }

    @Test
    void tracesEndpointIsUsedAsIs() {
        Optional<SpanExporter> exporter = SpanExporter.fromEnv(Map.of(
                "OTEL_EXPORTER_OTLP_ENDPOINT", "http://other:4318",
                "OTEL_EXPORTER_OTLP_TRACES_ENDPOINT", "http://collector:4318/custom"));

        assertThat(exporter.get().endpoint()).isEqualTo(URI.create("http://collector:4318/custom"));
    }

    @Test
    void jsonIsOtlpWithTheSpanIdentity() {
        Span span = new Span(
                "HTTP POST",
                CONTEXT,
                "1111111111111111",
                SpanExporter.KIND_CLIENT,
                Instant.ofEpochSecond(10, 5),
                Instant.ofEpochSecond(11),
                Map.of("http.response.status_code", 201),
                false);

        JsonNode root = Json.mapper().readTree(SpanExporter.toJson("taskplan-cli", List.of(span)));

        JsonNode resource = root.at("/resourceSpans/0/resource/attributes/0");
        assertThat(resource.get("key").asString()).isEqualTo("service.name");
        assertThat(resource.at("/value/stringValue").asString()).isEqualTo("taskplan-cli");
        JsonNode node = root.at("/resourceSpans/0/scopeSpans/0/spans/0");
        assertThat(node.get("traceId").asString()).isEqualTo("4bf92f3577b34da6a3ce929d0e0e4736");
        assertThat(node.get("spanId").asString()).isEqualTo("00f067aa0ba902b7");
        assertThat(node.get("parentSpanId").asString()).isEqualTo("1111111111111111");
        assertThat(node.get("name").asString()).isEqualTo("HTTP POST");
        assertThat(node.get("kind").asInt()).isEqualTo(SpanExporter.KIND_CLIENT);
        assertThat(node.get("startTimeUnixNano").asString()).isEqualTo("10000000005");
        assertThat(node.get("endTimeUnixNano").asString()).isEqualTo("11000000000");
        assertThat(node.at("/status/code").asInt()).isEqualTo(1);
        JsonNode status = node.get("attributes").get(0);
        assertThat(status.get("key").asString()).isEqualTo("http.response.status_code");
        assertThat(status.at("/value/intValue").asInt()).isEqualTo(201);
    }

    @Test
    void rootSpanHasNoParentAndErrorStatus() {
        Span span = new Span(
                "taskrun", CONTEXT, null, SpanExporter.KIND_INTERNAL, Instant.EPOCH, Instant.EPOCH, Map.of(), true);

        JsonNode node = Json.mapper()
                .readTree(SpanExporter.toJson("taskplan-runner", List.of(span)))
                .at("/resourceSpans/0/scopeSpans/0/spans/0");

        assertThat(node.has("parentSpanId")).isFalse();
        assertThat(node.at("/status/code").asInt()).isEqualTo(2);
    }

    @Test
    void exportPostsOtlpJsonToTheCollector() throws IOException {
        AtomicReference<String> received = new AtomicReference<>();
        AtomicReference<String> path = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            path.set(exchange.getRequestURI().getPath());
            received.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
        });
        server.start();
        try {
            String base = "http://127.0.0.1:" + server.getAddress().getPort();
            SpanExporter exporter = SpanExporter.fromEnv(Map.of("OTEL_EXPORTER_OTLP_ENDPOINT", base))
                    .orElseThrow();
            Span span = new Span(
                    "taskrun",
                    CONTEXT,
                    null,
                    SpanExporter.KIND_INTERNAL,
                    Instant.EPOCH,
                    Instant.EPOCH,
                    Map.of(),
                    false);

            boolean accepted = exporter.export("taskplan-runner", List.of(span));

            assertThat(accepted).isTrue();
            assertThat(path.get()).isEqualTo("/v1/traces");
            assertThat(received.get()).contains("\"traceId\":\"4bf92f3577b34da6a3ce929d0e0e4736\"");
        } finally {
            server.stop(0);
        }
    }

    @Test
    void unreachableCollectorIsNotAnError() {
        SpanExporter exporter = SpanExporter.fromEnv(Map.of("OTEL_EXPORTER_OTLP_ENDPOINT", "http://127.0.0.1:1"))
                .orElseThrow();
        Span span = new Span(
                "taskrun", CONTEXT, null, SpanExporter.KIND_INTERNAL, Instant.EPOCH, Instant.EPOCH, Map.of(), false);

        assertThat(exporter.export("taskplan-runner", List.of(span))).isFalse();
    }
}
