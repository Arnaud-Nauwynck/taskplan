package org.taskplan.server.admission;

import java.net.URI;
import java.time.Duration;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.taskplan.server.core.ApiExceptions.InvalidException;
import tools.jackson.databind.JsonNode;

/**
 * The {@code webhook} form of an {@code admission-hook} (PRD.md, Admission hooks): where the hook is called, how its TLS
 * server is trusted and how long a call may take.
 *
 * @param url the http or https endpoint the request is posted to
 * @param caBundle PEM certificates that replace the default trust for this hook, or null for the default trust
 * @param timeout the whole call (connect and response); default 2 s, at most 10 s
 */
public record WebhookConfig(URI url, String caBundle, Duration timeout) {

    /** Timeout of a webhook that does not set one. */
    public static final Duration DEFAULT_TIMEOUT = Duration.ofSeconds(2);

    /** Longest timeout a webhook may ask for. */
    public static final Duration MAX_TIMEOUT = Duration.ofSeconds(10);

    private static final Pattern DURATION = Pattern.compile("(\\d+)(ms|s)");

    public WebhookConfig {
        if (url == null) {
            throw new IllegalArgumentException("a webhook needs a url");
        }
        if (timeout == null || timeout.isZero() || timeout.isNegative() || timeout.compareTo(MAX_TIMEOUT) > 0) {
            throw new IllegalArgumentException("a webhook timeout must be above 0 and at most " + MAX_TIMEOUT);
        }
    }

    /**
     * Parses the {@code webhook} member of a hook body.
     *
     * @param webhook the member, an object with {@code url} and optionally {@code caBundle} and {@code timeout}
     * @param hook the hook's id, for the error message
     * @throws InvalidException (400) when the member is not usable
     */
    public static WebhookConfig parse(JsonNode webhook, String hook) {
        JsonNode urlNode = webhook.get("url");
        String text = urlNode == null || urlNode.isNull() ? null : urlNode.asString();
        URI url = parseUrl(text, hook);

        JsonNode caNode = webhook.get("caBundle");
        String caBundle = caNode == null || caNode.isNull() || caNode.asString().isBlank() ? null : caNode.asString();

        JsonNode timeoutNode = webhook.get("timeout");
        Duration timeout = timeoutNode == null || timeoutNode.isNull()
                ? DEFAULT_TIMEOUT
                : parseDuration(timeoutNode.asString(), hook);
        if (timeout.isZero() || timeout.compareTo(MAX_TIMEOUT) > 0) {
            throw new InvalidException("hook '" + hook + "': webhook timeout must be above 0 and at most 10s");
        }
        return new WebhookConfig(url, caBundle, timeout);
    }

    private static URI parseUrl(String text, String hook) {
        if (text == null || text.isBlank()) {
            throw new InvalidException("hook '" + hook + "': webhook needs a url");
        }
        URI uri;
        try {
            uri = URI.create(text);
        } catch (IllegalArgumentException malformed) {
            throw new InvalidException("hook '" + hook + "': webhook url is not a valid URI");
        }
        String scheme = uri.getScheme();
        if (!("http".equalsIgnoreCase(scheme) || "https".equalsIgnoreCase(scheme)) || uri.getHost() == null) {
            throw new InvalidException("hook '" + hook + "': webhook url must be an absolute http or https url");
        }
        return uri;
    }

    /** Parses {@code 500ms} or {@code 2s}; a bare number is refused. */
    static Duration parseDuration(String text, String hook) {
        Matcher m = DURATION.matcher(text == null ? "" : text.trim());
        if (!m.matches()) {
            throw new InvalidException("hook '" + hook + "': webhook timeout must look like 500ms or 2s");
        }
        long amount = Long.parseLong(m.group(1));
        return "ms".equals(m.group(2)) ? Duration.ofMillis(amount) : Duration.ofSeconds(amount);
    }
}
