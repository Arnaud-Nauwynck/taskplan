package org.taskplan.cli;

import org.taskplan.cli.cmd.VersionCommand;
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
        subcommands = {VersionCommand.class})
public class TaskplanCommand implements Runnable {

    @Mixin
    GlobalOptions options;

    @Spec
    CommandSpec spec;

    public GlobalOptions options() {
        return options;
    }

    @Override
    public void run() {
        throw new ParameterException(spec.commandLine(), "Missing command");
    }
}
