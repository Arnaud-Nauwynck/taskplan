package org.taskplan.cli.runner;

import java.util.ArrayList;
import java.util.List;

/**
 * Parsing and allowlist check of a task's {@code contextCommands} (PRD.md, Privileged task fields). A command is one
 * argv line that is executed directly, never through a shell.
 */
final class ContextCommands {

    /** The allowlist of a pool that sets no {@code contextCommandAllowlist}. */
    static final List<String> DEFAULT_ALLOWLIST = List.of("taskplan", "git log", "git diff", "git status", "git show");

    private static final String SHELL_SYNTAX = "|;&<>`";

    private static final List<String> GIT_DENIED_OPTIONS = List.of("output", "no-index", "ext-diff");
    private static final List<String> TASKPLAN_DENIED_OPTIONS = List.of("server", "token");
    private static final List<String> TASKPLAN_READS = List.of("get", "list", "show", "context", "logs", "version");

    private ContextCommands() {}

    /**
     * Splits a command line into its argv. Single and double quotes group, a backslash escapes outside single quotes,
     * and nothing is expanded.
     *
     * @throws IllegalArgumentException on shell control syntax, a line break, an unterminated quote or an empty command
     */
    static List<String> parse(String line) {
        List<String> argv = new ArrayList<>();
        StringBuilder word = new StringBuilder();
        boolean inWord = false;
        char quote = 0;
        for (int i = 0; i < line.length(); i++) {
            char c = line.charAt(i);
            if (c == '\n' || c == '\r' || c == '\0') {
                throw new IllegalArgumentException("line breaks are not allowed");
            }
            if (quote != 0 && c == quote) {
                quote = 0;
            } else if (c == '\\' && quote != '\'') {
                if (++i == line.length()) {
                    throw new IllegalArgumentException("trailing backslash");
                }
                word.append(line.charAt(i));
                inWord = true;
            } else if (quote != 0) {
                word.append(c);
            } else if (c == '\'' || c == '"') {
                quote = c;
                inWord = true;
            } else if (SHELL_SYNTAX.indexOf(c) >= 0 || line.startsWith("$(", i)) {
                throw new IllegalArgumentException("shell syntax is not allowed: " + c);
            } else if (c == ' ' || c == '\t') {
                if (inWord) {
                    argv.add(word.toString());
                    word.setLength(0);
                    inWord = false;
                }
            } else {
                word.append(c);
                inWord = true;
            }
        }
        if (quote != 0) {
            throw new IllegalArgumentException("unterminated quote");
        }
        if (inWord) {
            argv.add(word.toString());
        }
        if (argv.isEmpty()) {
            throw new IllegalArgumentException("empty command");
        }
        return argv;
    }

    /**
     * Whether {@code argv} starts with the tokens of an allowed prefix and has no argument that reaches beyond it (see
     * {@link #escapes}).
     *
     * @param allowlist the pool's prefixes; null means {@link #DEFAULT_ALLOWLIST}, empty allows nothing
     */
    static boolean allowed(List<String> argv, List<String> allowlist) {
        for (String entry : allowlist == null ? DEFAULT_ALLOWLIST : allowlist) {
            List<String> prefix = List.of(entry.strip().split("\\s+"));
            if (argv.size() >= prefix.size()
                    && argv.subList(0, prefix.size()).equals(prefix)
                    && !escapes(argv, prefix.size())) {
                return true;
            }
        }
        return false;
    }

    /**
     * Whether the arguments of {@code git} or {@code taskplan} do more than the allowed prefix says: write a file, read
     * one outside the checkout, run another program, or send the run's token elsewhere. The bare prefix
     * {@code taskplan} allows the reading subcommands only; a longer prefix names the subcommand it allows. Other
     * programs are not checked: listing one allows all its arguments. This narrows the allowlist and does not replace
     * the sandbox.
     */
    private static boolean escapes(List<String> argv, int prefixSize) {
        List<String> arguments = argv.subList(1, argv.size());
        return switch (argv.get(0)) {
            case "git" ->
                arguments.stream().anyMatch(a -> isOption(a, GIT_DENIED_OPTIONS))
                        // git diff compares any two files, without --no-index, when a path is outside the checkout.
                        || (arguments.contains("diff") && arguments.stream().anyMatch(ContextCommands::outside));
            case "taskplan" ->
                (prefixSize == 1 && (argv.size() < 2 || !TASKPLAN_READS.contains(argv.get(1))))
                        // An argument starting with @ makes picocli read further arguments from that file.
                        || arguments.stream().anyMatch(a -> a.startsWith("@") || isOption(a, TASKPLAN_DENIED_OPTIONS));
            default -> false;
        };
    }

    /** Whether {@code argument} is one of the long options, spelled out or abbreviated as git accepts it. */
    private static boolean isOption(String argument, List<String> options) {
        if (!argument.startsWith("--") || argument.length() == 2) {
            return false;
        }
        int equals = argument.indexOf('=');
        String name = argument.substring(2, equals < 0 ? argument.length() : equals);
        return options.stream().anyMatch(option -> option.startsWith(name));
    }

    private static boolean outside(String argument) {
        return argument.startsWith("/") || List.of(argument.split("/")).contains("..");
    }
}
