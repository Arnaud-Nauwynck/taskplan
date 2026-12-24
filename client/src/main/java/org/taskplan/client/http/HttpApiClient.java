package org.taskplan.client.http;

import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import org.taskplan.client.Json;
import org.taskplan.client.api.ApiClient;
import org.taskplan.client.api.ApiClient.ApiWatch;
import org.taskplan.client.api.ApiClient.ListOptions;
import org.taskplan.client.api.ApiClient.Propagation;
import org.taskplan.client.api.ApiClient.WatchOptions;
import org.taskplan.client.api.ApiException;
import org.taskplan.client.api.GoneException;
import org.taskplan.client.api.ListPage;
import org.taskplan.client.model.Resource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * The HTTP implementation of {@link ApiClient} on the JDK {@link HttpClient}: standalone (no Spring), so the CLI, the runner
 * and external operators share it, and it stays native-image friendly.
 *
 * <p>Paths are relative to {@code <server>/api/v1}. Requests carry {@code Authorization: Bearer} when a token is set,
 * {@code Taskplan-Agent} when an agent is set, and {@code User-Agent}. Watches use NDJSON over chunked HTTP (PRD.md, Watch).
 *
 * <p>Instances are thread-safe. {@link #close()} releases the JDK client; watches opened from it must be closed first.
 */
public final class HttpApiClient implements ApiClient, AutoCloseable {

    /** Every REST endpoint lives under this prefix (PRD.md, API versioning). */
    public static final String BASE_PATH = "/api/v1";

    private static final String JSON = "application/json";
    private static final String MERGE_PATCH = "application/merge-patch+json";
    private static final String NDJSON = "application/x-ndjson";
    private static final String OCTETS = "application/octet-stream";

    /** The bytes of one upload request, under the server's 2 MiB request limit. */
    private static final int UPLOAD_PIECE_BYTES = 1 << 20;

    private final URI base;
    private final String token;
    private final String agent;
    private final String userAgent;
    private final Duration timeout;
    private final HttpClient http;

    private HttpApiClient(Builder builder, HttpClient http) {
        this.base = URI.create(stripTrailingSlashes(builder.serverUrl) + BASE_PATH);
        this.token = builder.token;
        this.agent = builder.agent;
        this.userAgent = builder.userAgent;
        this.timeout = builder.timeout;
        this.http = http;
    }

    /** A client for the server at {@code serverUrl} (for example {@code http://localhost:8080}). */
    public static Builder builder(String serverUrl) {
        return new Builder(serverUrl);
    }

    /** Builds an {@link HttpApiClient}. */
    public static final class Builder {
        private final String serverUrl;
        private String token;
        private String agent;
        private String userAgent = "taskplan-client";
        private Duration timeout = Duration.ofSeconds(30);
        private HttpClient http;

        private Builder(String serverUrl) {
            this.serverUrl = java.util.Objects.requireNonNull(serverUrl, "serverUrl");
        }

        /** The bearer token sent with every request, or none. */
        public Builder token(String token) {
            this.token = token;
            return this;
        }

        /** The agent name sent as {@code Taskplan-Agent}, or none. */
        public Builder agent(String agent) {
            this.agent = agent;
            return this;
        }

        /** The {@code User-Agent} value (for example {@code taskplan/0.1.0}). */
        public Builder userAgent(String userAgent) {
            this.userAgent = userAgent;
            return this;
        }

        /** The timeout of a request that gets no response, and of the connection set-up. Default 30 s. */
        public Builder timeout(Duration timeout) {
            this.timeout = java.util.Objects.requireNonNull(timeout, "timeout");
            return this;
        }

        /** Uses this JDK client instead of a new one (tests, shared pools). */
        public Builder httpClient(HttpClient http) {
            this.http = http;
            return this;
        }

        public HttpApiClient build() {
            HttpClient client = http != null
                    ? http
                    : HttpClient.newBuilder()
                            .connectTimeout(timeout)
                            .followRedirects(HttpClient.Redirect.NEVER)
                            .build();
            return new HttpApiClient(this, client);
        }
    }

    @Override
    public Resource get(String plan, String type, String id) {
        HttpResponse<String> response = send(request(itemPath(plan, type, id)).GET());
        return parseResource(expectSuccess(response));
    }

    @Override
    public ListPage list(ListOptions options) {
        String query = query(
                "inherit", String.valueOf(options.inherit()),
                "subtree", options.subtree() ? "true" : null,
                "labelSelector", options.labelSelector(),
                "fieldSelector", options.fieldSelector(),
                "limit", options.limit() > 0 ? String.valueOf(options.limit()) : null,
                "continue", options.continueToken());
        HttpResponse<String> response = send(
                request(collectionPath(options.plan(), options.type()) + query).GET());
        JsonNode root = Json.mapper().readTree(expectSuccess(response));
        List<Resource> items = new ArrayList<>();
        for (JsonNode item : root.path("items")) {
            items.add(Json.mapper().treeToValue(item, Resource.class));
        }
        String next = Json.text(root.path("continue"));
        return new ListPage(items, root.path("version").longValue(), next);
    }

    @Override
    public Resource create(String plan, String type, ObjectNode body) {
        HttpRequest.Builder request = request(collectionPath(plan, type))
                .header("Content-Type", JSON)
                .POST(HttpRequest.BodyPublishers.ofString(Json.write(body, false), StandardCharsets.UTF_8));
        return parseResource(expectSuccess(send(request)));
    }

    @Override
    public Resource patch(String plan, String type, String id, ObjectNode patch, Long expectedVersion) {
        HttpRequest.Builder request = request(itemPath(plan, type, id))
                .header("Content-Type", MERGE_PATCH)
                .method("PATCH", HttpRequest.BodyPublishers.ofString(Json.write(patch, false), StandardCharsets.UTF_8));
        if (expectedVersion != null) {
            request.header("If-Match", "\"" + expectedVersion + "\"");
        }
        return parseResource(expectSuccess(send(request)));
    }

    @Override
    public Resource delete(String plan, String type, String id, Long expectedVersion) {
        return delete(plan, type, id, expectedVersion, null);
    }

    @Override
    public Resource delete(String plan, String type, String id, Long expectedVersion, Propagation propagation) {
        String query = query("propagation", propagation == null ? null : propagation.wireName());
        HttpRequest.Builder request = request(itemPath(plan, type, id) + query).DELETE();
        if (expectedVersion != null) {
            request.header("If-Match", "\"" + expectedVersion + "\"");
        }
        String body = expectSuccess(send(request));
        return body.isBlank() ? null : parseResource(body);
    }

    @Override
    public String upload(String plan, byte[] content) {
        String path = collectionPath(plan, "artifact") + "/uploads";
        int sent = Math.min(content.length, UPLOAD_PIECE_BYTES);
        HttpResponse<String> started = send(request(path)
                .header("Content-Type", OCTETS)
                .POST(HttpRequest.BodyPublishers.ofByteArray(content, 0, sent)));
        // a server without blobs, or too old to have the route
        if (started.statusCode() == 404 || started.statusCode() == 405) {
            throw new UnsupportedOperationException("the server takes no artifact uploads: " + started.body());
        }
        String ref = Json.text(Json.mapper().readTree(expectSuccess(started)).path("contentRef"));
        while (sent < content.length) {
            int length = Math.min(content.length - sent, UPLOAD_PIECE_BYTES);
            expectSuccess(send(request(path + "/" + segment(ref) + "?offset=" + sent)
                    .header("Content-Type", OCTETS)
                    .PUT(HttpRequest.BodyPublishers.ofByteArray(content, sent, length))));
            sent += length;
        }
        return ref;
    }

    @Override
    public byte[] content(String plan, String artifactId) {
        HttpRequest request = request(itemPath(plan, "artifact", artifactId) + "/content")
                .setHeader("Accept", OCTETS)
                .GET()
                .build();
        try {
            HttpResponse<byte[]> response = http.send(request, HttpResponse.BodyHandlers.ofByteArray());
            if (response.statusCode() != 200) {
                throw refusal(response.statusCode(), new String(response.body(), StandardCharsets.UTF_8));
            }
            return response.body();
        } catch (IOException e) {
            throw transport(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new UncheckedIOException(new InterruptedIOException("interrupted"));
        }
    }

    @Override
    public ApiWatch watch(WatchOptions options) {
        String sinceVersion = String.valueOf(options.sinceVersion());
        String path;
        if (options.plan() == null) {
            // Cross-plan watch: GET /watch?types=...
            path = "/watch"
                    + query(
                            "types", String.join(",", options.types()),
                            "labelSelector", options.labelSelector(),
                            "sinceVersion", sinceVersion);
        } else {
            path = collectionPath(options.plan(), options.types().get(0))
                    + query(
                            "watch",
                            "true",
                            "inherit",
                            String.valueOf(options.inherit()),
                            "subtree",
                            options.subtree() ? "true" : null,
                            "labelSelector",
                            options.labelSelector(),
                            "fieldSelector",
                            options.fieldSelector(),
                            "sinceVersion",
                            sinceVersion);
        }
        HttpRequest.Builder request = request(path).header("Accept", NDJSON).GET();
        try {
            HttpResponse<InputStream> response = openStream(request.build());
            int status = response.statusCode();
            if (status >= 200 && status < 300) {
                return HttpApiWatch.start(response.body());
            }
            String body = readAndClose(response.body());
            throw refusal(status, body);
        } catch (IOException e) {
            throw transport(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new UncheckedIOException(new InterruptedIOException("interrupted"));
        }
    }

    /**
     * Sends a request whose response body is a stream. An interrupted {@link HttpClient#send}, or a cancelled future, can
     * drop a response that is arriving, with its stream still open: the connection stays, and {@link #close()} waits for it
     * forever. So an interrupt does not cancel the exchange; the stream is closed when the response arrives, which the
     * request timeout bounds.
     */
    private HttpResponse<InputStream> openStream(HttpRequest request) throws IOException, InterruptedException {
        if (Thread.interrupted()) {
            throw new InterruptedException();
        }
        CompletableFuture<HttpResponse<InputStream>> pending =
                http.sendAsync(request, HttpResponse.BodyHandlers.ofInputStream());
        try {
            return pending.get();
        } catch (InterruptedException e) {
            pending.thenAccept(late -> {
                try {
                    late.body().close();
                } catch (IOException closing) {
                    // the stream is already broken: nothing left to release
                }
            });
            throw e;
        } catch (ExecutionException e) {
            if (e.getCause() instanceof IOException cause) {
                throw cause;
            }
            throw new IOException(e.getCause());
        }
    }

    /**
     * Asks for a scoped token ({@code POST /tokens}): {@code {expiresInSeconds, rules, roles, constraints}}, all optional.
     *
     * @return the bearer token
     */
    public String issueToken(ObjectNode tokenRequest) {
        HttpRequest.Builder request = request("/tokens")
                .header("Content-Type", JSON)
                .POST(HttpRequest.BodyPublishers.ofString(Json.write(tokenRequest, false), StandardCharsets.UTF_8));
        return Json.mapper()
                .readTree(expectSuccess(send(request)))
                .path("token")
                .asString();
    }

    /** Releases the JDK client's resources; open watches must be closed before. */
    @Override
    public void close() {
        if (http instanceof AutoCloseable closeable) {
            try {
                closeable.close();
            } catch (Exception e) {
                throw new IllegalStateException("cannot close the HTTP client", e);
            }
        }
    }

    /** The request timeout in use. */
    public Duration timeout() {
        return timeout;
    }

    // ---- request plumbing ----

    private HttpRequest.Builder request(String path) {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(base + path))
                .timeout(timeout)
                .header("Accept", JSON)
                .header("User-Agent", userAgent);
        if (token != null) {
            request.header("Authorization", "Bearer " + token);
        }
        if (agent != null) {
            request.header("Taskplan-Agent", agent);
        }
        return request;
    }

    private HttpResponse<String> send(HttpRequest.Builder request) {
        try {
            return http.send(request.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        } catch (IOException e) {
            throw transport(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new UncheckedIOException(new InterruptedIOException("interrupted"));
        }
    }

    /** The body of a 2xx response; any other status is thrown as an {@link ApiException} carrying the problem body. */
    private static String expectSuccess(HttpResponse<String> response) {
        int status = response.statusCode();
        if (status < 200 || status >= 300) {
            throw refusal(status, response.body());
        }
        return response.body();
    }

    private static ApiException refusal(int status, String body) {
        String message = "HTTP " + status + (body == null || body.isBlank() ? "" : ": " + body);
        return status == 410 ? new GoneException(message, body) : new ApiException(status, message, body);
    }

    private static UncheckedIOException transport(IOException e) {
        return new UncheckedIOException(e);
    }

    private static String readAndClose(java.io.InputStream in) throws IOException {
        try (in) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private static Resource parseResource(String json) {
        return Json.mapper().readValue(json, Resource.class);
    }

    private static String collectionPath(String plan, String type) {
        return "/plans/" + segment(plan) + "/" + segment(type);
    }

    private static String itemPath(String plan, String type, String id) {
        return collectionPath(plan, type) + "/" + segment(id);
    }

    /** A path segment, percent-encoded (a space is {@code %20}, never {@code +}). */
    private static String segment(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20");
    }

    /**
     * A query string of the non-null {@code name, value} pairs, starting with {@code ?}, or the empty string when none.
     */
    private static String query(String... pairs) {
        StringBuilder out = new StringBuilder();
        for (int i = 0; i + 1 < pairs.length; i += 2) {
            if (pairs[i + 1] == null) {
                continue;
            }
            out.append(out.isEmpty() ? '?' : '&')
                    .append(pairs[i])
                    .append('=')
                    .append(URLEncoder.encode(pairs[i + 1], StandardCharsets.UTF_8));
        }
        return out.toString();
    }

    private static String stripTrailingSlashes(String url) {
        String result = url;
        while (result.endsWith("/")) {
            result = result.substring(0, result.length() - 1);
        }
        return result;
    }
}
