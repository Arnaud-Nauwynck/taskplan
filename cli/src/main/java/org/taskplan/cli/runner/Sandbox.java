package org.taskplan.cli.runner;

import java.nio.file.Path;
import java.util.List;

/**
 * The slot sandbox the context commands of a task run in (PRD.md, Privileged task fields). An implementation must not
 * run the command as root.
 */
@FunctionalInterface
public interface Sandbox {

    /**
     * The command line that runs {@code argv} in the sandbox of the slot at {@code dir}. A wrapper that resets the
     * environment (such as {@code sudo}) must pass on the variables it is started with.
     */
    List<String> wrap(List<String> argv, Path dir);

    /**
     * The sandbox of a runner that itself runs as the dedicated, unprivileged OS user of its slot: the command is run as
     * it is. The caller asserts that the user is dedicated; only root is detected here.
     *
     * @throws IllegalStateException when this process runs as root
     */
    static Sandbox dedicatedUser() {
        if ("root".equals(System.getProperty("user.name"))) {
            throw new IllegalStateException("context commands must not run as root");
        }
        return (argv, dir) -> argv;
    }
}
