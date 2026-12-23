package org.taskplan.cli.config;

import picocli.CommandLine.Option;
import picocli.CommandLine.ScopeType;

/**
 * Options accepted by every command. They carry only what was given on the command line; {@link ClientConfig} applies the
 * environment, the config file and the defaults.
 */
public class GlobalOptions {

    @Option(
            names = "--server",
            scope = ScopeType.INHERIT,
            description = "Server base URL (env TASKPLAN_URL, config key url; default http://localhost:8080).")
    String server;

    @Option(
            names = "--token",
            scope = ScopeType.INHERIT,
            description = "API key or bearer token (env TASKPLAN_TOKEN, config key token).")
    String token;

    @Option(
            names = "--plan",
            scope = ScopeType.INHERIT,
            description = "Plan path, e.g. proj.feature-x (env TASKPLAN_PLAN, config key plan).")
    String plan;

    @Option(
            names = "--agent",
            scope = ScopeType.INHERIT,
            description = "Agent name reported with writes (env TASKPLAN_AGENT, config key agent).")
    String agent;

    @Option(names = "--pretty", scope = ScopeType.INHERIT, description = "Indent the JSON written to stdout.")
    boolean pretty;

    public String server() {
        return server;
    }

    public String token() {
        return token;
    }

    public String plan() {
        return plan;
    }

    public String agent() {
        return agent;
    }

    public boolean pretty() {
        return pretty;
    }
}
