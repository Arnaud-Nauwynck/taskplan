package org.taskplan.cli;

import picocli.CommandLine;

/** Entry point of the {@code taskplan} executable. */
public final class Main {

    private Main() {}

    public static void main(String[] args) {
        System.exit(newCommandLine().execute(args));
    }

    /** The configured command line, shared by {@link #main} and tests. */
    public static CommandLine newCommandLine() {
        return new CommandLine(new TaskplanCommand());
    }
}
