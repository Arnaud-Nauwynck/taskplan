package org.taskplan.cli.cmd;

import java.util.LinkedHashMap;
import java.util.Map;
import org.taskplan.cli.TaskplanCommand;
import org.taskplan.cli.config.ClientConfig;
import org.taskplan.client.Json;
import picocli.CommandLine.Command;
import picocli.CommandLine.Model.CommandSpec;
import picocli.CommandLine.ParameterException;
import picocli.CommandLine.ParentCommand;
import picocli.CommandLine.Spec;

/** {@code taskplan config}: inspects the client configuration. No server call. */
@Command(
        name = "config",
        description = "Inspect the client configuration.",
        subcommands = {ConfigCommand.View.class})
public class ConfigCommand implements Runnable {

    @ParentCommand
    TaskplanCommand root;

    @Spec
    CommandSpec spec;

    @Override
    public void run() {
        throw new ParameterException(spec.commandLine(), "Missing subcommand: config view");
    }

    /** {@code taskplan config view}: prints the effective settings as JSON, the token masked. */
    @Command(name = "view", description = "Print the effective configuration as JSON, token masked.")
    public static class View implements Runnable {

        @ParentCommand
        ConfigCommand parent;

        @Spec
        CommandSpec spec;

        @Override
        public void run() {
            ClientConfig config = parent.root.config();
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("url", config.url());
            out.put("token", config.masked().token());
            out.put("agent", config.agent());
            out.put("plan", config.plan());
            out.put("configFile", config.configFile().toString());
            spec.commandLine()
                    .getOut()
                    .println(Json.write(out, parent.root.options().pretty()));
        }
    }
}
