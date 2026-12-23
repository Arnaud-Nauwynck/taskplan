package org.taskplan.cli.tracker;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import org.taskplan.client.Json;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * The Linear GraphQL calls of the issue importer: lists the issues of a team over every page, then fetches each issue's
 * comments. Waits out {@code 429} answers before a retry, and reports GraphQL {@code errors} as a failure. The transport and the
 * sleep are injected, so the tests need no network.
 *
 * <p>The endpoint is {@code https://api.linear.app/graphql}. The token is a personal API key, sent as the {@code Authorization}
 * header without a prefix (as Linear documents for personal keys).
 */
public final class LinearClient {

    /** The GraphQL endpoint of Linear. */
    static final String ENDPOINT = "https://api.linear.app/graphql";

    /** Items per page asked from every connection. */
    static final int PAGE_SIZE = 50;

    /** Retries after a rate-limit answer before the request fails. */
    static final int MAX_RATE_LIMIT_RETRIES = 3;

    /** Wait when a rate-limit answer gives no {@code Retry-After}. */
    static final Duration DEFAULT_WAIT = Duration.ofSeconds(60);

    /** Lists the issues of a team. {@code $team} is the team key (for example ENG); {@code $after} is a page cursor or null. */
    static final String ISSUES_QUERY = """
            query Issues($team: String!, $after: String) {
              issues(first: %d, after: $after, filter: { team: { key: { eq: $team } } }) {
                pageInfo { hasNextPage endCursor }
                nodes {
                  id identifier title description url createdAt updatedAt dueDate
                  priority estimate
                  state { name type }
                  labels { nodes { name } }
                  project { name }
                  cycle { number name }
                  parent { identifier }
                  creator { name }
                  assignee { name }
                  relations { nodes { type relatedIssue { identifier } } }
                  inverseRelations { nodes { type issue { identifier } } }
                }
              }
            }
            """.formatted(PAGE_SIZE);

    /** Lists the comments of one issue, by its id. {@code $after} is a page cursor or null. */
    static final String COMMENTS_QUERY = """
            query Comments($id: String!, $after: String) {
              issue(id: $id) {
                comments(first: %d, after: $after) {
                  pageInfo { hasNextPage endCursor }
                  nodes { body createdAt user { name } }
                }
              }
            }
            """.formatted(PAGE_SIZE);

    /** One HTTP response: status, the {@code Retry-After} header (or null) and the body. */
    record Response(int status, String retryAfter, String body) {}

    /** Sends a POST of a JSON body; the implementation reports HTTP errors as a status, not an exception. */
    interface Transport {
        Response post(String body) throws IOException, InterruptedException;
    }

    /** Waits before a retry. */
    interface Sleeper {
        void sleep(Duration duration) throws InterruptedException;
    }

    /** A request that failed: an HTTP error, GraphQL errors, or a rate limit that did not clear. */
    static final class LinearException extends IOException {
        private static final long serialVersionUID = 1L;

        LinearException(String message) {
            super(message);
        }
    }

    private final Transport transport;
    private final Sleeper sleeper;

    LinearClient(Transport transport, Sleeper sleeper) {
        this.transport = transport;
        this.sleeper = sleeper;
    }

    /** A client that calls {@link #ENDPOINT} over HTTPS with the personal API key {@code token}. */
    public static LinearClient http(String token) {
        HttpClient http = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(30))
                .followRedirects(HttpClient.Redirect.NORMAL)
                .build();
        Transport transport = body -> {
            HttpRequest request = HttpRequest.newBuilder(URI.create(ENDPOINT))
                    .timeout(Duration.ofSeconds(60))
                    .header("Accept", "application/json")
                    .header("Content-Type", "application/json")
                    .header("Authorization", token)
                    .header("User-Agent", "taskplan-import")
                    .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
                    .build();
            HttpResponse<String> response =
                    http.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            return new Response(
                    response.statusCode(),
                    response.headers().firstValue("Retry-After").orElse(null),
                    response.body());
        };
        return new LinearClient(transport, Thread::sleep);
    }

    /** The GraphQL request body for a query and its variables. */
    static String requestBody(String query, String team, String after) {
        ObjectNode body = Json.mapper().createObjectNode();
        body.put("query", query);
        ObjectNode variables = body.putObject("variables");
        if (team != null) {
            variables.put("team", team);
        }
        if (after == null) {
            variables.putNull("after");
        } else {
            variables.put("after", after);
        }
        return Json.write(body, false);
    }

    /** Every issue of the team with the given key, across all pages (without comments). */
    public List<JsonNode> issues(String team) throws IOException, InterruptedException {
        List<JsonNode> issues = new ArrayList<>();
        String after = null;
        while (true) {
            JsonNode connection = data(requestBody(ISSUES_QUERY, team, after)).path("issues");
            connection.path("nodes").forEach(issues::add);
            JsonNode pageInfo = connection.path("pageInfo");
            String cursor = text(pageInfo, "endCursor");
            if (!pageInfo.path("hasNextPage").asBoolean(false) || cursor.isEmpty()) {
                return issues;
            }
            after = cursor;
        }
    }

    /** Every comment of one issue, across all pages, as the {@code comments} connection nodes. */
    List<JsonNode> comments(String issueId) throws IOException, InterruptedException {
        List<JsonNode> comments = new ArrayList<>();
        String after = null;
        while (true) {
            ObjectNode body = Json.mapper().createObjectNode();
            body.put("query", COMMENTS_QUERY);
            ObjectNode variables = body.putObject("variables");
            variables.put("id", issueId);
            if (after == null) {
                variables.putNull("after");
            } else {
                variables.put("after", after);
            }
            JsonNode connection = data(Json.write(body, false)).path("issue").path("comments");
            connection.path("nodes").forEach(comments::add);
            JsonNode pageInfo = connection.path("pageInfo");
            String cursor = text(pageInfo, "endCursor");
            if (!pageInfo.path("hasNextPage").asBoolean(false) || cursor.isEmpty()) {
                return comments;
            }
            after = cursor;
        }
    }

    /** One issue's bundle: {@code {"issue": <node with comments>}} (see {@link LinearImport}). */
    public JsonNode bundle(JsonNode issue) throws IOException, InterruptedException {
        ObjectNode withComments = ((ObjectNode) issue).deepCopy();
        withComments.putObject("comments").putArray("nodes").addAll(comments(text(issue, "id")));
        ObjectNode bundle = Json.mapper().createObjectNode();
        bundle.set("issue", withComments);
        return bundle;
    }

    /**
     * Sends one GraphQL request, waiting out rate limits, and returns its {@code data}.
     *
     * @throws LinearException for an HTTP error, a GraphQL {@code errors} answer, or a rate limit that did not clear
     */
    private JsonNode data(String body) throws IOException, InterruptedException {
        Response response = transport.post(body);
        for (int retry = 0; retry < MAX_RATE_LIMIT_RETRIES && response.status() == 429; retry++) {
            sleeper.sleep(waitFor(response));
            response = transport.post(body);
        }
        if (response.status() == 429) {
            throw new LinearException("Linear is still rate limited after " + MAX_RATE_LIMIT_RETRIES + " waits");
        }
        if (response.status() < 200 || response.status() >= 300) {
            throw new LinearException("Linear answered " + response.status() + ": " + summary(response.body()));
        }
        JsonNode answer = Json.mapper().readTree(response.body());
        if (!answer.isObject()) {
            throw new LinearException("Linear did not answer a JSON object");
        }
        JsonNode errors = answer.path("errors");
        if (errors.isArray() && !errors.isEmpty()) {
            throw new LinearException("Linear GraphQL errors: " + summary(errors.toString()));
        }
        JsonNode data = answer.path("data");
        if (!data.isObject()) {
            throw new LinearException("Linear answer has no data");
        }
        return data;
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

    private static String text(JsonNode node, String name) {
        return node.path(name).asString("").strip();
    }

    private static String summary(String body) {
        String flat = body == null ? "" : body.replaceAll("\\s+", " ").strip();
        return flat.length() > 200 ? flat.substring(0, 200) + "..." : flat;
    }
}
