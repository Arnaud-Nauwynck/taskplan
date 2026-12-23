package org.taskplan.cli.config;

import java.nio.file.Path;
import java.util.Map;

/**
 * The effective client settings. Each value resolves in this order: command-line flag, environment variable, config file,
 * built-in default (PRD.md, Client rules). Blank values count as unset.
 *
 * @param url server base URL
 * @param token API key or bearer token, or null
 * @param agent agent name reported with writes, or null
 * @param plan plan path, or null
 * @param configFile the config file that was read (it may not exist)
 */
public record ClientConfig(String url, String token, String agent, String plan, Path configFile) {

    /** Used when neither a flag, an environment variable nor the file gives a URL. */
    public static final String DEFAULT_URL = "http://localhost:8080";

    /** Token shown in {@code config view} in place of the secret. */
    public static final String MASK = "****";

    /**
     * Resolves the settings.
     *
     * @param flags the global options as given on the command line (unset ones are null)
     * @param env environment variables (TASKPLAN_URL, TASKPLAN_TOKEN, TASKPLAN_PLAN, TASKPLAN_AGENT)
     * @param configFile the config file to read; a missing file contributes nothing
     */
    public static ClientConfig resolve(GlobalOptions flags, Map<String, String> env, Path configFile) {
        Map<String, String> file = ConfigFile.read(configFile);
        String url = first(flags.server(), env.get("TASKPLAN_URL"), file.get("url"));
        return new ClientConfig(
                url == null ? DEFAULT_URL : url,
                first(flags.token(), env.get("TASKPLAN_TOKEN"), file.get("token")),
                first(flags.agent(), env.get("TASKPLAN_AGENT"), file.get("agent")),
                first(flags.plan(), env.get("TASKPLAN_PLAN"), file.get("plan")),
                configFile);
    }

    /** This configuration with the token replaced by {@link #MASK} (or left null). */
    public ClientConfig masked() {
        return new ClientConfig(url, token == null ? null : MASK, agent, plan, configFile);
    }

    /** The first value that is neither null nor blank, or null. */
    static String first(String... candidates) {
        for (String candidate : candidates) {
            if (candidate != null && !candidate.isBlank()) {
                return candidate;
            }
        }
        return null;
    }
}
