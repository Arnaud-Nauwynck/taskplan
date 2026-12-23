package org.taskplan.cli.cmd;

import org.taskplan.cli.TaskplanCommand;
import picocli.CommandLine.Command;
import picocli.CommandLine.Model.CommandSpec;
import picocli.CommandLine.ParentCommand;
import picocli.CommandLine.Spec;

/**
 * {@code taskplan vcs ...}: the VCS linkage helpers (PRD.md, VCS linkage). {@code vcs trailer} adds the {@code Taskplan:}
 * trailer to a commit message (a {@code commit-msg} hook); {@code vcs github-event} applies a recorded GitHub webhook payload
 * to the tasks it names.
 */
@Command(
        name = "vcs",
        description = "VCS linkage: commit trailers and GitHub webhook events that update tasks.",
        subcommands = {VcsTrailerCommand.class, VcsGitHubEventCommand.class})
public class VcsCommand implements Runnable {

    @ParentCommand
    TaskplanCommand root;

    @Spec
    CommandSpec spec;

    @Override
    public void run() {
        spec.commandLine().usage(spec.commandLine().getErr());
    }
}
