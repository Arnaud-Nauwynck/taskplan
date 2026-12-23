package org.taskplan.cli.tracker;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.taskplan.client.Json;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * The GitHub REST calls of the issue importer: lists every page of an endpoint (following {@code Link: rel="next"}) and
 * waits out rate limits ({@code 429}, or {@code 403} with {@code x-ratelimit-remaining: 0} or {@code Retry-After}) before it
 * retries. The transport and the sleep are injected, so the tests need no network.
 *
 * <p>The endpoints (GitHub REST, API version {@value #API_VERSION}): {@code GET /repos/{repo}/issues?state=all} (pull
 * requests included, they are filtered out by the mapping), {@code GET /repos/{repo}/issues/{n}/comments} and
 * {@code GET /repos/{repo}/issues/{n}/dependencies/blocked_by}.
 */
public final class GitHubClient {

    /** Default API base URL; {@code --api-url} overrides it, for GitHub Enterprise. */
    public static final String DEFAULT_API_URL = "https://api.github.com";

    /** Value of the {@code X-GitHub-Api-Version} header. */
    static final String API_VERSION = "2022-11-28";

    /** Items per page asked from every list endpoint (GitHub's maximum). */
    static final int PER_PAGE = 100;

    /** Retries after a rate-limit answer before the request fails. */
    static final int MAX_RATE_LIMIT_RETRIES = 3;

    /** Wait when a rate-limit answer gives no reset time. */
    static final Duration DEFAULT_WAIT = Duration.ofSeconds(60);

    private static final Pattern NEXT_LINK = Pattern.compile("<([^>]+)>\\s*;\\s*rel=\"?next\"?");

    /** One HTTP response: status, lower-cased headers and body. */
    record Response(int status, Map<String, String> headers, String body) {

        String header(String name) {
            return headers.get(name.toLowerCase(Locale.ROOT));
        }
    }

    /** Sends a GET; the implementation reports HTTP errors as a status, not an exception. */
    interface Transport {
        Response get(String url) throws IOException, InterruptedException;
    }

    /** Waits for a rate-limit reset. */
    interface Sleeper {
        void sleep(Duration duration) throws InterruptedException;
    }

    /** A request that failed: a non-rate-limited HTTP error, or a rate limit that did not clear. */
    static final class GitHubException extends IOException {
        private static final long serialVersionUID = 1L;

        GitHubException(String message) {
            super(message);
        }
    }

    private final Transport transport;
    private final Sleeper sleeper;
    private final long nowEpochSeconds;

    GitHubClient(Transport transport, Sleeper sleeper, long nowEpochSeconds) {
        this.transport = transport;
        this.sleeper = sleeper;
        this.nowEpochSeconds = nowEpochSeconds;
    }

    /** A client that calls {@code apiUrl} over HTTPS with {@code token} (null for anonymous). */
    public static GitHubClient http(String apiUrl, String token) {
        HttpClient http = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(30))
                .followRedirects(HttpClient.Redirect.NORMAL)
                .build();
        Transport transport = url -> {
            HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(url))
                    .timeout(Duration.ofSeconds(60))
                    .header("Accept", "application/vnd.github+json")
                    .header("X-GitHub-Api-Version", API_VERSION)
                    .header("User-Agent", "taskplan-import")
                    .GET();
            if (token != null) {
                request.header("Authorization", "Bearer " + token);
            }
            HttpResponse<String> response =
                    http.send(request.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            Map<String, String> headers = new HashMap<>();
            response.headers()
                    .map()
                    .forEach((name, values) -> headers.put(name.toLowerCase(Locale.ROOT), values.get(0)));
            return new Response(response.statusCode(), headers, response.body());
        };
        return new GitHubClient(transport, Thread::sleep, System.currentTimeMillis() / 1000);
    }

    /** The API base for a repo's list endpoint: {@code <api>/repos/<repo>/issues}, with the page size and state set. */
    public static String issuesUrl(String apiUrl, String repo) {
        return apiUrl + "/repos/" + repo + "/issues?state=all&sort=created&direction=asc&per_page=" + PER_PAGE;
    }

    static String commentsUrl(String apiUrl, String repo, int number) {
        return apiUrl + "/repos/" + repo + "/issues/" + number + "/comments?per_page=" + PER_PAGE;
    }

    static String blockedByUrl(String apiUrl, String repo, int number) {
        return apiUrl + "/repos/" + repo + "/issues/" + number + "/dependencies/blocked_by?per_page=" + PER_PAGE;
    }

    /** The URL of the next page in a {@code Link} header, if there is one. */
    static Optional<String> nextLink(String linkHeader) {
        if (linkHeader == null) {
            return Optional.empty();
        }
        Matcher m = NEXT_LINK.matcher(linkHeader);
        return m.find() ? Optional.of(m.group(1)) : Optional.empty();
    }

    /**
     * Every item of a list endpoint, across all pages.
     *
     * @throws GitHubException on a non-2xx answer that is not a cleared rate limit, or a body that is not a JSON array
     */
    public List<JsonNode> list(String firstUrl) throws IOException, InterruptedException {
        List<JsonNode> items = new ArrayList<>();
        Optional<String> url = Optional.of(firstUrl);
        while (url.isPresent()) {
            Response response = get(url.get());
            if (response.status() < 200 || response.status() >= 300) {
                throw new GitHubException(
                        "GET " + url.get() + " answered " + response.status() + ": " + summary(response.body()));
            }
            JsonNode page = Json.mapper().readTree(response.body());
            if (!page.isArray()) {
                throw new GitHubException("GET " + url.get() + " did not answer a JSON array");
            }
            page.forEach(items::add);
            url = nextLink(response.header("link"));
        }
        return items;
    }

    /** Sends a GET, waiting out rate limits and retrying up to {@link #MAX_RATE_LIMIT_RETRIES} times. */
    Response get(String url) throws IOException, InterruptedException {
        Response response = transport.get(url);
        for (int retry = 0; retry < MAX_RATE_LIMIT_RETRIES && isRateLimited(response); retry++) {
            sleeper.sleep(waitFor(response));
            response = transport.get(url);
        }
        if (isRateLimited(response)) {
            throw new GitHubException(
                    "GET " + url + " is still rate limited after " + MAX_RATE_LIMIT_RETRIES + " waits");
        }
        return response;
    }

    /** One issue's bundle: the REST issue, its comments and its blockers (see {@link GitHubImport}). */
    public JsonNode bundle(String apiUrl, String repo, JsonNode issue) throws IOException, InterruptedException {
        int number = issue.get("number").asInt();
        ObjectNode bundle = Json.mapper().createObjectNode();
        bundle.set("issue", issue);
        bundle.set(
                "comments",
                arrayOf(issue.path("comments").asInt(0) > 0 ? list(commentsUrl(apiUrl, repo, number)) : List.of()));
        bundle.set(
                "blockedBy",
                arrayOf(
                        issue.path("issue_dependencies_summary")
                                                .path("blocked_by")
                                                .asInt(1)
                                        > 0
                                ? list(blockedByUrl(apiUrl, repo, number))
                                : List.of()));
        return bundle;
    }

    private static ArrayNode arrayOf(List<JsonNode> items) {
        ArrayNode array = Json.mapper().createArrayNode();
        items.forEach(array::add);
        return array;
    }

    private static boolean isRateLimited(Response response) {
        if (response.status() == 429) {
            return true;
        }
        return response.status() == 403
                && ("0".equals(response.header("x-ratelimit-remaining")) || response.header("retry-after") != null);
    }

    /** The wait the answer asks for: {@code Retry-After}, else the reset time, else {@link #DEFAULT_WAIT}; at least 1 second. */
    Duration waitFor(Response response) {
        String retryAfter = response.header("retry-after");
        if (retryAfter != null && retryAfter.strip().matches("\\d+")) {
            return atLeastOneSecond(Duration.ofSeconds(Long.parseLong(retryAfter.strip())));
        }
        String reset = response.header("x-ratelimit-reset");
        if (reset != null && reset.strip().matches("\\d+")) {
            return atLeastOneSecond(Duration.ofSeconds(Long.parseLong(reset.strip()) - nowEpochSeconds));
        }
        return DEFAULT_WAIT;
    }

    private static Duration atLeastOneSecond(Duration wait) {
        return wait.compareTo(Duration.ofSeconds(1)) < 0 ? Duration.ofSeconds(1) : wait;
    }

    private static String summary(String body) {
        String flat = body == null ? "" : body.replaceAll("\\s+", " ").strip();
        return flat.length() > 200 ? flat.substring(0, 200) + "..." : flat;
    }
}
