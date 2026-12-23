package org.taskplan.server.operators.client;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import org.taskplan.server.core.ApiException;
import org.taskplan.server.core.ApiException.FieldError;
import org.taskplan.server.core.ApiExceptions.AlreadyExistsException;
import org.taskplan.server.core.ApiExceptions.BusyException;
import org.taskplan.server.core.ApiExceptions.ForbiddenException;
import org.taskplan.server.core.ApiExceptions.GoneException;
import org.taskplan.server.core.ApiExceptions.InvalidException;
import org.taskplan.server.core.ApiExceptions.NotFoundException;
import org.taskplan.server.core.ApiExceptions.TypeConflictException;
import org.taskplan.server.core.ApiExceptions.UnauthorizedException;
import org.taskplan.server.core.ApiExceptions.VersionConflictException;
import org.taskplan.server.core.ErrorCode;
import org.taskplan.server.core.ListResult;
import org.taskplan.server.core.Resource;
import org.taskplan.server.core.ResourceCodec;
import org.taskplan.server.core.ResourceKey;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * The {@link ApiClient} of an operator that runs outside the server's JVM: the REST API over the JDK {@link HttpClient},
 * with a bearer token. Each call runs as the token's principal, so RBAC and admission are those of any REST client.
 *
 * <p>Errors come back as the same {@link ApiException} classes the in-process client throws, decoded from the problem
 * document; a 410 is a {@link GoneException}, both from a refused watch and from an ERROR event on the stream.
 *
 * <p>A subtree list or watch is sent as {@code subtree=true} (without {@code inherit}). For {@code plan == null} the list
 * is {@code GET /resources/{type}} and the watch {@code GET /watch?types=}; both cover every plan, so {@code subtree}
 * adds nothing there. The cross-plan watch has no field selector, so a watch of every plan with one throws
 * {@link UnsupportedOperationException} rather than answer a different selection. Lists and watches carry resources as
 * any REST client sees them: without the server's secrets (a webhook subscription's {@code secret}).
 */
public final class HttpApiClient implements ApiClient {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final String BASE_PATH = "/api/v1";
    private static final String JSON_TYPE = "application/json";
    private static final String MERGE_PATCH = "application/merge-patch+json";
    private static final String NDJSON = "application/x-ndjson";

    private final URI base;
    private final String token;
    private final HttpClient http;

    /**
     * @param serverUrl the server's base URL, for example {@code http://localhost:8080}
     * @param token the bearer token of the operator's principal
     */
    public HttpApiClient(String serverUrl, String token, HttpClient http) {
        this.base = URI.create(stripTrailingSlashes(Objects.requireNonNull(serverUrl, "serverUrl")) + BASE_PATH);
        this.token = Objects.requireNonNull(token, "token");
        this.http = Objects.requireNonNull(http, "http");
    }

    @Override
    public Resource get(ResourceKey key) {
        return parseResource(expectSuccess(send(request(itemPath(key)).GET())));
    }

    @Override
    public ListResult list(ListOptions options) {
        boolean everyPlan = options.plan() == null;
        String path =
                everyPlan ? "/resources/" + segment(options.type()) : collectionPath(options.plan(), options.type());
        String query = query(
                "inherit", everyPlan || options.subtree() ? null : String.valueOf(options.inherit()),
                "subtree", !everyPlan && options.subtree() ? "true" : null,
                "labelSelector", options.labelSelector(),
                "fieldSelector", options.fieldSelector(),
                "limit", String.valueOf(options.limit()),
                "continue", options.continueToken());
        JsonNode page = JSON.readTree(expectSuccess(send(request(path + query).GET())));
        List<Resource> items = new ArrayList<>();
        for (JsonNode item : page.path("items")) {
            items.add(ResourceCodec.fromJson(item.toString().getBytes(StandardCharsets.UTF_8)));
        }
        JsonNode next = page.path("continue");
        String token = next.isNull() || next.isMissingNode() ? null : next.stringValue();
        return new ListResult(items, page.path("version").longValue(), token);
    }

    @Override
    public Resource create(String plan, String type, ObjectNode body) {
        HttpRequest.Builder request = request(collectionPath(plan, type))
                .header("Content-Type", JSON_TYPE)
                .POST(HttpRequest.BodyPublishers.ofString(body.toString(), StandardCharsets.UTF_8));
        return parseResource(expectSuccess(send(request)));
    }

    @Override
    public Resource patch(ResourceKey key, ObjectNode patch, Long expectedVersion) {
        HttpRequest.Builder request = request(itemPath(key))
                .header("Content-Type", MERGE_PATCH)
                .method("PATCH", HttpRequest.BodyPublishers.ofString(patch.toString(), StandardCharsets.UTF_8));
        return parseResource(expectSuccess(send(withIfMatch(request, expectedVersion))));
    }

    @Override
    public Resource delete(ResourceKey key, Long expectedVersion) {
        String body = expectSuccess(send(withIfMatch(request(itemPath(key)).DELETE(), expectedVersion)));
        return body.isBlank() ? null : parseResource(body);
    }

    @Override
    public ApiWatch watch(WatchOptions options) {
        String path;
        if (options.plan() == null) {
            if (options.fieldSelector() != null) {
                throw new UnsupportedOperationException("the cross-plan watch has no field selector");
            }
            path = "/watch"
                    + query(
                            "types", options.type(),
                            "labelSelector", options.labelSelector(),
                            "sinceVersion", String.valueOf(options.sinceVersion()));
        } else {
            path = collectionPath(options.plan(), options.type())
                    + query(
                            "watch",
                            "true",
                            "inherit",
                            options.subtree() ? null : String.valueOf(options.inherit()),
                            "subtree",
                            options.subtree() ? "true" : null,
                            "labelSelector",
                            options.labelSelector(),
                            "fieldSelector",
                            options.fieldSelector(),
                            "sinceVersion",
                            String.valueOf(options.sinceVersion()));
        }
        HttpRequest request = request(path).header("Accept", NDJSON).GET().build();
        try {
            HttpResponse<InputStream> response = http.send(request, HttpResponse.BodyHandlers.ofInputStream());
            if (response.statusCode() / 100 == 2) {
                return HttpApiWatch.start(response.body(), options.sinceVersion());
            }
            throw refusal(response.statusCode(), readAndClose(response.body()));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new UncheckedIOException(new IOException("interrupted", e));
        }
    }

    // ---- request plumbing ----

    private HttpRequest.Builder request(String path) {
        return HttpRequest.newBuilder(URI.create(base + path))
                .header("Accept", JSON_TYPE)
                .header("Authorization", "Bearer " + token);
    }

    private HttpResponse<String> send(HttpRequest.Builder request) {
        try {
            return http.send(request.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new UncheckedIOException(new IOException("interrupted", e));
        }
    }

    private static HttpRequest.Builder withIfMatch(HttpRequest.Builder request, Long expectedVersion) {
        return expectedVersion == null ? request : request.header("If-Match", "\"" + expectedVersion + "\"");
    }

    /** The body of a 2xx response; any other status is thrown as the matching {@link ApiException}. */
    private static String expectSuccess(HttpResponse<String> response) {
        int status = response.statusCode();
        if (status / 100 != 2) {
            throw refusal(status, response.body());
        }
        return response.body();
    }

    /** Decodes a problem document into the exception the in-process client would have thrown. */
    static RuntimeException refusal(int status, String body) {
        JsonNode problem = parseQuietly(body);
        String detail = text(problem.path("detail"));
        String key = text(problem.path("resourceKey"));
        String code = text(problem.path("code"));
        String message = detail != null ? detail : "HTTP " + status;
        return switch (status) {
            case 401 -> new UnauthorizedException(message);
            case 403 -> new ForbiddenException(message);
            case 404 -> new NotFoundException(message, key);
            case 410 -> new GoneException(message);
            case 409 ->
                switch (code == null ? "" : code) {
                    case "version_conflict" -> new VersionConflictException(message, key);
                    case "already_exists" -> new AlreadyExistsException(message, key);
                    case "busy" -> new BusyException(message, key);
                    default -> new TypeConflictException(knownCode(code, ErrorCode.VERSION_CONFLICT), message, key);
                };
            case 400, 422 -> new InvalidException(knownCode(code, ErrorCode.INVALID), message, fieldErrors(problem));
            default -> new IllegalStateException("HTTP " + status + ": " + message);
        };
    }

    private static ErrorCode knownCode(String code, ErrorCode fallback) {
        if (code != null) {
            for (ErrorCode known : ErrorCode.values()) {
                if (known.code().equals(code)) {
                    return known;
                }
            }
        }
        return fallback;
    }

    private static List<FieldError> fieldErrors(JsonNode problem) {
        List<FieldError> errors = new ArrayList<>();
        for (JsonNode error : problem.path("errors")) {
            errors.add(new FieldError(text(error.path("pointer")), text(error.path("message"))));
        }
        return errors;
    }

    private static Resource parseResource(String json) {
        return ResourceCodec.fromJson(json.getBytes(StandardCharsets.UTF_8));
    }

    private static JsonNode parseQuietly(String body) {
        try {
            return body == null || body.isBlank() ? JSON.missingNode() : JSON.readTree(body);
        } catch (RuntimeException e) {
            return JSON.missingNode();
        }
    }

    private static String text(JsonNode node) {
        return node.isString() ? node.stringValue() : null;
    }

    private static String readAndClose(InputStream in) throws IOException {
        try (in) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private static String collectionPath(String plan, String type) {
        return "/plans/" + segment(plan) + "/" + segment(type);
    }

    private static String itemPath(ResourceKey key) {
        return collectionPath(key.plan(), key.type()) + "/" + segment(key.id());
    }

    /** A path segment, percent-encoded (a space is {@code %20}, never {@code +}). */
    private static String segment(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20");
    }

    /** A query string of the non-null {@code name, value} pairs, starting with {@code ?}, or the empty string. */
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
