package org.taskplan.cli;

import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.util.Map;
import org.taskplan.cli.cmd.AdminCommand;
import org.taskplan.cli.cmd.ClaimCommand;
import org.taskplan.cli.cmd.CloseCommand;
import org.taskplan.cli.cmd.ConfigCommand;
import org.taskplan.cli.cmd.ContextCommand;
import org.taskplan.cli.cmd.ExportCommand;
import org.taskplan.cli.cmd.ImportCommand;
import org.taskplan.cli.cmd.LogsCommand;
import org.taskplan.cli.cmd.McpCommand;
import org.taskplan.cli.cmd.NextCommand;
import org.taskplan.cli.cmd.ResourceVerbs;
import org.taskplan.cli.cmd.RunnerCommand;
import org.taskplan.cli.cmd.ServerCommand;
import org.taskplan.cli.cmd.ShowCommand;
import org.taskplan.cli.cmd.UnclaimCommand;
import org.taskplan.cli.cmd.UpdateCommand;
import org.taskplan.cli.cmd.VcsCommand;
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
        subcommands = {
            VersionCommand.class,
            ConfigCommand.class,
            ResourceVerbs.Get.class,
            ResourceVerbs.ListCmd.class,
            ResourceVerbs.Create.class,
            ResourceVerbs.Apply.class,
            ResourceVerbs.Patch.class,
            ResourceVerbs.Delete.class,
            ResourceVerbs.Watch.class,
            LogsCommand.class,
            ExportCommand.class,
            ImportCommand.class,
            ShowCommand.class,
            ContextCommand.class,
            UpdateCommand.class,
            McpCommand.class,
            CloseCommand.class,
            VcsCommand.class,
            ClaimCommand.class,
            UnclaimCommand.class,
            NextCommand.class,
            RunnerCommand.class,
            ServerCommand.class,
            AdminCommand.class
        })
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
