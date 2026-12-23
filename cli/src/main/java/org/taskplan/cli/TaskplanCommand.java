package org.taskplan.cli;

import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.util.Map;
import org.taskplan.cli.cmd.ConfigCommand;
import org.taskplan.cli.cmd.VersionCommand;
import org.taskplan.cli.config.ClientConfig;
import org.taskplan.cli.config.ConfigFile;
import org.taskplan.cli.config.GlobalOptions;
import picocli.CommandLine.Command;
import picocli.CommandLine.Mixin;
import picocli.CommandLine.Model.CommandSpec;
import picocli.CommandLine.ParameterException;
import picocli.CommandLine.Spec;

/** Root command. Stdout only ever carries JSON; usage and diagnostics go to stderr. */
@Command(
        name = "taskplan",
        description = "Task DAG tracker for AI agents: thin JSON client over the taskplan REST API.",
        mixinStandardHelpOptions = false,
        subcommands = {VersionCommand.class, ConfigCommand.class})
public class TaskplanCommand implements Runnable {

    @Mixin
    GlobalOptions options;

    @Spec
    CommandSpec spec;

    public GlobalOptions options() {
        return options;
    }

    /**
     * The effective settings: flag, then environment, then config file, then default. An unreadable or malformed config file
     * is a usage error (exit code 2).
     */
    public ClientConfig config() {
        Map<String, String> env = System.getenv();
        Path file = ConfigFile.defaultPath(env, System.getProperty("user.home"));
        try {
            return ClientConfig.resolve(options, env, file);
        } catch (IllegalArgumentException | UncheckedIOException e) {
            throw new ParameterException(spec.commandLine(), e.getMessage());
        }
    }

    @Override
    public void run() {
        throw new ParameterException(spec.commandLine(), "Missing command");
    }
}
