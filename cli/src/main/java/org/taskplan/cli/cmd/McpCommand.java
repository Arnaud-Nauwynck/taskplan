package org.taskplan.cli.cmd;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.UncheckedIOException;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.Callable;
import org.taskplan.cli.TaskplanCommand;
import org.taskplan.cli.config.ClientConfig;
import org.taskplan.cli.mcp.McpBridge;
import picocli.CommandLine.Command;
import picocli.CommandLine.Model.CommandSpec;
import picocli.CommandLine.ParentCommand;
import picocli.CommandLine.Spec;

/**
 * {@code taskplan mcp}: an MCP server on stdio for clients without HTTP transport. Each JSON-RPC line read from stdin is
 * forwarded to the server's {@code /mcp} endpoint with the configured URL, token and agent; replies go to stdout.
 */
@Command(
        name = "mcp",
        description = "Run an MCP stdio server that forwards to the server's /mcp endpoint (for clients without HTTP).")
public class McpCommand implements Callable<Integer> {

    /** Pause before the notification stream reconnects. */
    static final Duration RETRY_DELAY = Duration.ofSeconds(2);

    @ParentCommand
    TaskplanCommand root;

    @Spec
    CommandSpec spec;

    @Override
    public Integer call() {
        ClientConfig config = root.config();
        McpBridge bridge = new McpBridge(
                config,
                HttpClient.newBuilder()
                        .followRedirects(HttpClient.Redirect.NEVER)
                        .build(),
                spec.commandLine().getOut(),
                spec.commandLine().getErr(),
                RETRY_DELAY);
        try {
            bridge.run(new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8)));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return 0;
    }
}
