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
     * Whether {@code argv} starts with the tokens of an allowed prefix.
     *
     * @param allowlist the pool's prefixes; null means {@link #DEFAULT_ALLOWLIST}, empty allows nothing
     */
    static boolean allowed(List<String> argv, List<String> allowlist) {
        for (String entry : allowlist == null ? DEFAULT_ALLOWLIST : allowlist) {
            List<String> prefix = List.of(entry.strip().split("\\s+"));
            if (argv.size() >= prefix.size() && argv.subList(0, prefix.size()).equals(prefix)) {
                return true;
            }
        }
        return false;
    }
}
