package org.taskplan.cli.client;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpRequest.BodyPublisher;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.function.Consumer;
import java.util.stream.Collectors;
import org.taskplan.cli.config.ClientConfig;

/**
 * The HTTP layer every command uses: one call per request, JSON bodies, bearer auth, and a result that keeps the response
 * body as received. Paths are relative to the API base path {@value #BASE_PATH}.
 *
 * <p>Headers sent: {@code Authorization: Bearer} when a token is set, {@code Taskplan-Agent} when an agent is set,
 * {@code User-Agent: taskplan/<version>} always. Tracing ({@code traceparent}) is not implemented yet.
 */
public final class ApiClient {

    /** Every REST endpoint lives under this prefix (PRD.md, API versioning). */
    public static final String BASE_PATH = "/api/v1";

    /** Environment variable for the request timeout: seconds, or a number with suffix {@code ms}, {@code s} or {@code m}. */
    public static final String TIMEOUT_ENV = "TASKPLAN_TIMEOUT";

    /** Timeout when {@link #TIMEOUT_ENV} is unset. */
    public static final Duration DEFAULT_TIMEOUT = Duration.ofSeconds(30);

    private static final String JSON = "application/json";
    private static final String NDJSON = "application/x-ndjson";

    private final String baseUrl;
    private final ClientConfig config;
    private final HttpClient http;
    private final Duration timeout;
    private final String userAgent;

    private ApiClient(ClientConfig config, Duration timeout, HttpClient http) {
        this.config = config;
        this.baseUrl = stripTrailingSlashes(config.url()) + BASE_PATH;
        this.timeout = timeout;
        this.http = http;
        this.userAgent = "taskplan/" + version();
    }

    /**
     * A client for the settings in {@code config}, with the timeout taken from {@link #TIMEOUT_ENV} in {@code env}.
     *
     * @throws IllegalArgumentException when the timeout value cannot be parsed
     */
    public static ApiClient create(ClientConfig config, Map<String, String> env) {
        Duration timeout = parseTimeout(env.get(TIMEOUT_ENV));
        HttpClient http = HttpClient.newBuilder()
                .connectTimeout(timeout)
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
        return new ApiClient(config, timeout, http);
    }

    /** The request timeout in use. */
    public Duration timeout() {
        return timeout;
    }

    /**
     * Sends one request with a JSON body (none when {@code jsonBody} is null).
     *
     * <p>Never throws for HTTP errors: a status is a result. A request that gets no response (connection refused, timeout)
     * yields {@link ApiResult#NO_RESPONSE} with a problem document.
     */
    public ApiResult send(String method, String path, String jsonBody) {
        return send(method, path, jsonBody, JSON);
    }

    /** As {@link #send(String, String, String)}, with an explicit {@code Content-Type} (for example merge-patch). */
    public ApiResult send(String method, String path, String jsonBody, String contentType) {
        return send(method, path, jsonBody, contentType, Map.of());
    }

    /**
     * As {@link #send(String, String, String, String)}, with extra request headers (for example {@code If-Match}). An extra
     * header replaces the default of the same name, so {@code Accept} can be overridden.
     */
    public ApiResult send(
            String method, String path, String jsonBody, String contentType, Map<String, String> extraHeaders) {
        HttpRequest.Builder request = newRequest(path, extraHeaders);
        if (request == null) {
            return ApiResult.unavailable("invalid server URL or path: " + path);
        }
        BodyPublisher body = jsonBody == null ? BodyPublishers.noBody() : BodyPublishers.ofString(jsonBody);
        if (jsonBody != null) {
            request.header("Content-Type", contentType);
        }
        request.method(method.toUpperCase(Locale.ROOT), body);

        try {
            HttpResponse<String> response =
                    http.send(request.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            return new ApiResult(response.statusCode(), response.body());
        } catch (IOException e) {
            return ApiResult.unavailable(describe(e));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return ApiResult.unavailable("interrupted");
        }
    }

    /**
     * Opens a streaming {@code GET} (a watch) and hands each non-blank body line to {@code onLine} as it arrives.
     *
     * <p>The result is {@code 2xx} with an empty body once the server ends the stream, and the HTTP error (with its body)
     * otherwise. A stream that breaks after it opened, or a request that gets no response, yields
     * {@link ApiResult#NO_RESPONSE}: the caller may treat that as a dropped connection and resume.
     */
    public ApiResult stream(String path, Consumer<String> onLine) {
        HttpRequest.Builder request = newRequest(path, Map.of("Accept", NDJSON));
        if (request == null) {
            return ApiResult.unavailable("invalid server URL or path: " + path);
        }
        request.GET();
        try {
            HttpResponse<InputStream> response = http.send(request.build(), HttpResponse.BodyHandlers.ofInputStream());
            int status = response.statusCode();
            try (BufferedReader reader =
                    new BufferedReader(new InputStreamReader(response.body(), StandardCharsets.UTF_8))) {
                if (status < 200 || status >= 300) {
                    return new ApiResult(status, reader.lines().collect(Collectors.joining("\n")));
                }
                String line;
                while ((line = reader.readLine()) != null) {
                    if (!line.isBlank()) {
                        onLine.accept(line);
                    }
                }
                return new ApiResult(status, "");
            }
        } catch (IOException e) {
            return ApiResult.unavailable(describe(e));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return ApiResult.unavailable("interrupted");
        }
    }

    /** A request builder with the common headers, or null when the URL or path is invalid. */
    private HttpRequest.Builder newRequest(String path, Map<String, String> extraHeaders) {
        HttpRequest.Builder request;
        try {
            request = HttpRequest.newBuilder(URI.create(baseUrl + path))
                    .timeout(timeout)
                    .header("Accept", JSON)
                    .header("User-Agent", userAgent);
        } catch (IllegalArgumentException e) {
            return null;
        }
        if (config.token() != null) {
            request.header("Authorization", "Bearer " + config.token());
        }
        if (config.agent() != null) {
            request.header("Taskplan-Agent", config.agent());
        }
        extraHeaders.forEach(request::setHeader);
        return request;
    }

    /**
     * Parses a timeout: {@code null} or blank gives {@link #DEFAULT_TIMEOUT}; otherwise a whole number of seconds, or a
     * whole number followed by {@code ms}, {@code s} or {@code m}. The value must be positive.
     *
     * @throws IllegalArgumentException on any other value
     */
    public static Duration parseTimeout(String value) {
        if (value == null || value.isBlank()) {
            return DEFAULT_TIMEOUT;
        }
        String v = value.strip().toLowerCase(Locale.ROOT);
        long amount;
        Duration unit;
        int digits = 0;
        while (digits < v.length() && Character.isDigit(v.charAt(digits))) {
            digits++;
        }
        String suffix = v.substring(digits);
        try {
            amount = Long.parseLong(v.substring(0, digits));
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException(
                    TIMEOUT_ENV + " must be a number of seconds, e.g. 30 or 500ms: " + value);
        }
        unit = switch (suffix) {
            case "", "s" -> Duration.ofSeconds(1);
            case "ms" -> Duration.ofMillis(1);
            case "m" -> Duration.ofMinutes(1);
            default ->
                throw new IllegalArgumentException(
                        TIMEOUT_ENV + " must be a number of seconds, e.g. 30 or 500ms: " + value);
        };
        Duration timeout = unit.multipliedBy(amount);
        if (timeout.isZero() || timeout.isNegative()) {
            throw new IllegalArgumentException(TIMEOUT_ENV + " must be positive: " + value);
        }
        return timeout;
    }

    private static String describe(IOException e) {
        String message = e.getMessage();
        String kind = e.getClass().getSimpleName();
        return message == null || message.isBlank() ? kind : kind + ": " + message;
    }

    private static String stripTrailingSlashes(String url) {
        String result = url;
        while (result.endsWith("/")) {
            result = result.substring(0, result.length() - 1);
        }
        return result;
    }

    /** The client version from the build resource, or {@code unknown} outside a packaged build. */
    static String version() {
        Properties build = new Properties();
        try (InputStream in = ApiClient.class.getResourceAsStream("/org/taskplan/cli/version.properties")) {
            if (in != null) {
                build.load(in);
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        String version = build.getProperty("version", "unknown");
        return version.isBlank() || version.startsWith("${") ? "unknown" : version;
    }
}
