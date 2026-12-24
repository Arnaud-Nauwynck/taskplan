package org.taskplan.cli.vcs;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.TreeSet;

/**
 * The output files of {@code taskplan close --files-from-git}: the repo-relative paths changed in the git workspace at {@code
 * dir}, relative to a base ref.
 *
 * <p>The base is {@code $TASKPLAN_BASE_REF} when set (used as is). Otherwise it is the merge-base of {@code HEAD} with the first
 * of {@code origin/HEAD}, {@code origin/main}, {@code origin/master}, {@code main}, {@code master} that exists. The upstream
 * of the current branch is deliberately not used: a pushed feature branch is its own upstream, so its merge-base would be
 * {@code HEAD} and the committed work would be lost.
 *
 * <p>The result is the union of: tracked changes against the base (modified, added, deleted), staged changes, and untracked
 * files that are not ignored. It is deduplicated and sorted. Git runs with {@code -z}, so paths are never quoted.
 */
public final class GitFiles {

    /** Environment variable that overrides the base ref. */
    public static final String BASE_REF_ENV = "TASKPLAN_BASE_REF";

    /** Default-branch candidates, tried in order when no base ref is given. */
    static final List<String> DEFAULT_BRANCHES =
            List.of("origin/HEAD", "origin/main", "origin/master", "main", "master");

    private GitFiles() {}

    /**
     * The changed files of the git workspace containing {@code dir}.
     *
     * @param baseRefOverride the value of {@code TASKPLAN_BASE_REF}, or null/blank to resolve the default base
     * @throws IOException when git cannot run, {@code dir} is not in a repository, or no base can be found
     */
    public static List<String> changedFiles(Path dir, String baseRefOverride) throws IOException {
        String base = baseRef(dir, baseRefOverride);
        TreeSet<String> files = new TreeSet<>();
        files.addAll(nulSeparated(git(dir, "diff", "--name-only", "-z", base)));
        files.addAll(nulSeparated(git(dir, "diff", "--name-only", "-z", "--cached", base)));
        files.addAll(nulSeparated(git(dir, "ls-files", "--others", "--exclude-standard", "--full-name", "-z")));
        return List.copyOf(files);
    }

    /** The commit HEAD points to in the git workspace containing {@code dir}; a slot of a runner is detached at its base. */
    public static String headCommit(Path dir) throws IOException {
        return git(dir, "rev-parse", "--verify", "--end-of-options", "HEAD^{commit}")
                .strip();
    }

    /** The base commit to diff against: the override as given, else the merge-base with the first default branch found. */
    static String baseRef(Path dir, String baseRefOverride) throws IOException {
        if (baseRefOverride != null && !baseRefOverride.isBlank()) {
            return baseRefOverride.strip();
        }
        for (String branch : DEFAULT_BRANCHES) {
            if (gitOptional(dir, "rev-parse", "--verify", "--quiet", branch + "^{commit}") != null) {
                String mergeBase = gitOptional(dir, "merge-base", "HEAD", branch);
                if (mergeBase != null && !mergeBase.isBlank()) {
                    return mergeBase.strip();
                }
            }
        }
        throw new IOException("no base branch found (tried " + String.join(", ", DEFAULT_BRANCHES) + "); set "
                + BASE_REF_ENV + " to the commit to compare against");
    }

    static List<String> nulSeparated(String text) {
        List<String> parts = new ArrayList<>();
        for (String part : text.split("\0")) {
            if (!part.isEmpty()) {
                parts.add(part);
            }
        }
        return parts;
    }

    /** Runs git and returns its stdout; a non-zero exit is an {@link IOException} carrying stderr. */
    private static String git(Path dir, String... args) throws IOException {
        Result result = run(dir, args);
        if (result.exitCode() != 0) {
            throw new IOException("git " + args[0] + " failed (exit " + result.exitCode() + "): "
                    + result.stderr().strip());
        }
        return result.stdout();
    }

    /** Runs git and returns its stdout, or null when it exits non-zero (used for probes). */
    private static String gitOptional(Path dir, String... args) throws IOException {
        Result result = run(dir, args);
        return result.exitCode() == 0 ? result.stdout() : null;
    }

    private record Result(int exitCode, String stdout, String stderr) {}

    private static Result run(Path dir, String... args) throws IOException {
        List<String> command = new ArrayList<>();
        command.add("git");
        // The runner calls this in a slot after a task: no hook or monitor that the task put in the repository.
        command.addAll(List.of("-c", "core.hooksPath=/dev/null", "-c", "core.fsmonitor=false"));
        command.addAll(List.of(args));
        Process process = new ProcessBuilder(command).directory(dir.toFile()).start();
        process.getOutputStream().close();
        String stdout = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        String stderr = new String(process.getErrorStream().readAllBytes(), StandardCharsets.UTF_8);
        try {
            return new Result(process.waitFor(), stdout, stderr);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("interrupted while running git", e);
        }
    }
}
