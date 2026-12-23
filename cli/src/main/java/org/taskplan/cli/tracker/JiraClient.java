package org.taskplan.cli.tracker;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import org.taskplan.client.Json;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * The Jira REST calls of the issue importer: runs a JQL search over every page and fetches each issue's comments, waiting out
 * {@code 429} answers before a retry. The transport and the sleep are injected, so the tests need no network.
 *
 * <p>The endpoints depend on the {@link Deployment}. Jira Cloud (REST v3): {@code GET /rest/api/3/search/jql} with
 * {@code fields=*all}, paged by {@code nextPageToken} until {@code isLast}. Jira Data Center and Server (REST v2):
 * {@code GET /rest/api/2/search} with {@code fields=*all}, paged by {@code startAt} until {@code total}. Both read comments
 * from {@code GET /rest/api/{2|3}/issue/{key}/comment}, paged by {@code startAt}. Basic authentication with an email and an
 * API token when a user is given, else a bearer token.
 */
public final class JiraClient {

    /** Items per page asked from every endpoint (Jira's maximum for search). */
    static final int PAGE_SIZE = 100;

    /** Which Jira product is called: Cloud serves REST v3, Data Center and Server serve REST v2. */
    public enum Deployment {
        CLOUD("/rest/api/3"),
        SERVER("/rest/api/2");

        /** The REST API path prefix of this deployment. */
        final String apiPath;

        Deployment(String apiPath) {
            this.apiPath = apiPath;
        }
    }

    /** Retries after a rate-limit answer before the request fails. */
    static final int MAX_RATE_LIMIT_RETRIES = 3;

    /** Wait when a rate-limit answer gives no {@code Retry-After}. */
    static final Duration DEFAULT_WAIT = Duration.ofSeconds(60);

    /** One HTTP response: status, the {@code Retry-After} header (or null) and the body. */
    record Response(int status, String retryAfter, String body) {}

    /** Sends a GET; the implementation reports HTTP errors as a status, not an exception. */
    interface Transport {
        Response get(String url) throws IOException, InterruptedException;
    }

    /** Waits before a retry. */
    interface Sleeper {
        void sleep(Duration duration) throws InterruptedException;
    }

    /** A request that failed: a non-rate-limited HTTP error, or a rate limit that did not clear. */
    static final class JiraException extends IOException {
        private static final long serialVersionUID = 1L;

        JiraException(String message) {
            super(message);
        }
    }

    private final String baseUrl;
    private final Deployment deployment;
    private final Transport transport;
    private final Sleeper sleeper;

    JiraClient(String baseUrl, Transport transport, Sleeper sleeper) {
        this(baseUrl, Deployment.CLOUD, transport, sleeper);
    }

    JiraClient(String baseUrl, Deployment deployment, Transport transport, Sleeper sleeper) {
        this.baseUrl = baseUrl;
        this.deployment = deployment;
        this.transport = transport;
        this.sleeper = sleeper;
    }

    /**
     * A client that calls {@code baseUrl} over HTTPS. {@code user} (null for none) with {@code token} gives basic
     * authentication; with no user the token is sent as a bearer token.
     */
    public static JiraClient http(String baseUrl, Deployment deployment, String user, String token) {
        HttpClient http = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(30))
                .followRedirects(HttpClient.Redirect.NORMAL)
                .build();
        String authorization = user != null
                ? "Basic " + Base64.getEncoder().encodeToString((user + ":" + token).getBytes(StandardCharsets.UTF_8))
                : "Bearer " + token;
        Transport transport = url -> {
            HttpRequest request = HttpRequest.newBuilder(URI.create(url))
                    .timeout(Duration.ofSeconds(60))
                    .header("Accept", "application/json")
                    .header("Authorization", authorization)
                    .header("User-Agent", "taskplan-import")
                    .GET()
                    .build();
            HttpResponse<String> response =
                    http.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            return new Response(
                    response.statusCode(),
                    response.headers().firstValue("Retry-After").orElse(null),
                    response.body());
        };
        return new JiraClient(stripTrailingSlash(baseUrl), deployment, transport, Thread::sleep);
    }

    /** The Cloud search URL for one page; {@code pageToken} is null for the first page. */
    static String searchUrl(String baseUrl, String jql, String pageToken) {
        StringBuilder url = new StringBuilder(baseUrl)
                .append(Deployment.CLOUD.apiPath)
                .append("/search/jql?jql=")
                .append(encode(jql))
                .append("&fields=*all&maxResults=")
                .append(PAGE_SIZE);
        if (pageToken != null) {
            url.append("&nextPageToken=").append(encode(pageToken));
        }
        return url.toString();
    }

    /** The Data Center / Server search URL for one page starting at {@code startAt}. */
    static String searchUrlServer(String baseUrl, String jql, int startAt) {
        return baseUrl + Deployment.SERVER.apiPath + "/search?jql=" + encode(jql) + "&fields=*all&startAt=" + startAt
                + "&maxResults=" + PAGE_SIZE;
    }

    /** The comments URL for one page of an issue. */
    static String commentsUrl(String baseUrl, Deployment deployment, String key, int startAt) {
        return baseUrl + deployment.apiPath + "/issue/" + encode(key) + "/comment?startAt=" + startAt + "&maxResults="
                + PAGE_SIZE;
    }

    /** Every issue matched by {@code jql}, across all pages. */
    public List<JsonNode> search(String jql) throws IOException, InterruptedException {
        return deployment == Deployment.SERVER ? searchServer(jql) : searchCloud(jql);
    }

    private List<JsonNode> searchCloud(String jql) throws IOException, InterruptedException {
        List<JsonNode> issues = new ArrayList<>();
        String next = null;
        do {
            JsonNode page = json(searchUrl(baseUrl, jql, next));
            page.path("issues").forEach(issues::add);
            boolean last = page.path("isLast").asBoolean(false);
            String token = page.path("nextPageToken").asString("").strip();
            next = last || token.isEmpty() ? null : token;
        } while (next != null);
        return issues;
    }

    private List<JsonNode> searchServer(String jql) throws IOException, InterruptedException {
        List<JsonNode> issues = new ArrayList<>();
        int startAt = 0;
        while (true) {
            JsonNode page = json(searchUrlServer(baseUrl, jql, startAt));
            JsonNode items = page.path("issues");
            if (!items.isArray() || items.isEmpty()) {
                break;
            }
            items.forEach(issues::add);
            startAt += items.size();
            if (startAt >= page.path("total").asInt(startAt)) {
                break;
            }
        }
        return issues;
    }

    /** Every comment of one issue, across all pages. */
    List<JsonNode> comments(String key) throws IOException, InterruptedException {
        List<JsonNode> comments = new ArrayList<>();
        int startAt = 0;
        while (true) {
            JsonNode page = json(commentsUrl(baseUrl, deployment, key, startAt));
            JsonNode items = page.path("comments");
            if (!items.isArray() || items.isEmpty()) {
                break;
            }
            items.forEach(comments::add);
            startAt += items.size();
            if (startAt >= page.path("total").asInt(startAt)) {
                break;
            }
        }
        return comments;
    }

    /** One issue's bundle: the REST issue and its comments (see {@link JiraImport}). */
    public JsonNode bundle(JsonNode issue) throws IOException, InterruptedException {
        ObjectNode bundle = Json.mapper().createObjectNode();
        bundle.set("issue", issue);
        ArrayNode comments = bundle.putArray("comments");
        for (JsonNode comment : comments(text(issue, "key"))) {
            comments.add(comment);
        }
        return bundle;
    }

    /** Sends a GET for a JSON object, waiting out rate limits and retrying up to {@link #MAX_RATE_LIMIT_RETRIES} times. */
    private JsonNode json(String url) throws IOException, InterruptedException {
        Response response = transport.get(url);
        for (int retry = 0; retry < MAX_RATE_LIMIT_RETRIES && response.status() == 429; retry++) {
            sleeper.sleep(waitFor(response));
            response = transport.get(url);
        }
        if (response.status() == 429) {
            throw new JiraException("GET " + url + " is still rate limited after " + MAX_RATE_LIMIT_RETRIES + " waits");
        }
        if (response.status() < 200 || response.status() >= 300) {
            throw new JiraException("GET " + url + " answered " + response.status() + ": " + summary(response.body()));
        }
        JsonNode body = Json.mapper().readTree(response.body());
        if (!body.isObject()) {
            throw new JiraException("GET " + url + " did not answer a JSON object");
        }
        return body;
    }

    /** The wait the answer asks for: {@code Retry-After} in seconds, else {@link #DEFAULT_WAIT}; at least 1 second. */
    static Duration waitFor(Response response) {
        String retryAfter = response.retryAfter();
        if (retryAfter != null && retryAfter.strip().matches("\\d+")) {
            Duration wait = Duration.ofSeconds(Long.parseLong(retryAfter.strip()));
            return wait.compareTo(Duration.ofSeconds(1)) < 0 ? Duration.ofSeconds(1) : wait;
        }
        return DEFAULT_WAIT;
    }

    private static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    private static String stripTrailingSlash(String url) {
        return url.endsWith("/") ? url.substring(0, url.length() - 1) : url;
    }

    private static String text(JsonNode node, String name) {
        return node.path(name).asString("").strip();
    }

    private static String summary(String body) {
        String flat = body == null ? "" : body.replaceAll("\\s+", " ").strip();
        return flat.length() > 200 ? flat.substring(0, 200) + "..." : flat;
    }
}
