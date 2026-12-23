package org.taskplan.cli.config;

import picocli.CommandLine.Option;
import picocli.CommandLine.ScopeType;

/**
 * Options accepted by every command. Each one falls back to an environment variable, so agents can set them once per
 * shell.
 */
public class GlobalOptions {

    @Option(
            names = "--server",
            scope = ScopeType.INHERIT,
            defaultValue = "${env:TASKPLAN_SERVER:-http://localhost:8080}",
            description = "Server base URL (env TASKPLAN_SERVER, default ${DEFAULT-VALUE}).")
    String server;

    @Option(
            names = "--token",
            scope = ScopeType.INHERIT,
            defaultValue = "${env:TASKPLAN_TOKEN}",
            description = "API key or bearer token (env TASKPLAN_TOKEN).")
    String token;

    @Option(
            names = "--plan",
            scope = ScopeType.INHERIT,
            defaultValue = "${env:TASKPLAN_PLAN}",
            description = "Plan path, e.g. proj.feature-x (env TASKPLAN_PLAN).")
    String plan;

    @Option(
            names = "--agent",
            scope = ScopeType.INHERIT,
            defaultValue = "${env:TASKPLAN_AGENT}",
            description = "Agent name reported with writes (env TASKPLAN_AGENT).")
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
