package org.taskplan.cli.runner;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;
import org.taskplan.client.Json;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * Provisioning of slot checkouts with git, the recipe of {@code cli/src/test/gitspike/slot.sh} (PRD-technical.md, Runner).
 *
 * <pre>
 * &lt;root&gt;/mirrors/&lt;hash of the URL&gt;/   one bare partial repository per repository URL, shared by the slots
 * &lt;root&gt;/slots/&lt;n&gt;/                  the worktree of slot n
 * &lt;root&gt;/slots/&lt;n&gt;.json              what it was provisioned from, written only on success
 * &lt;root&gt;/slots/&lt;n&gt;.base              the commit it was last provisioned or cleaned at
 * &lt;root&gt;/logs/slot-&lt;n&gt;.log           the output of the last provisioning, then of the cleanings
 * &lt;root&gt;/kept/slot-&lt;n&gt;-*.diff        work that was neither pushed nor stored on the server
 * </pre>
 *
 * <p>Writers of a shared repository (fetch, its config, its worktrees) hold a lock on {@code mirrors/<hash>.lock}, against
 * other slots and other runner processes. A slot directory belongs to one runner process at a time.
 *
 * <p>git and the setup commands run as the runner's user, not in a sandbox, without the runner's {@code TASKPLAN_*}
 * variables: the pool template is administrator configuration.
 *
 * <p>A task runs as that user too and can write to the shared repository. So that nothing it leaves there runs later,
 * the runner's git runs no hooks, and before a repository or a slot is used again its hooks are deleted and its config
 * files written anew ({@link GitDirs}). This does not separate tasks that run at the same time, nor cover files outside
 * the runner's root, such as the user's own git config.
 */
final class WorkspaceProvisioner implements Provisioner {

    /** The longest one git command or setup command may run. */
    static final Duration STEP_TIMEOUT = Duration.ofHours(1);

    /** How long a process left by a killed runner has to end before it is killed. */
    private static final Duration KILL_GRACE = Duration.ofSeconds(10);

    /** How much of the output of a failed step goes into the message. */
    private static final int MESSAGE_TAIL = 1000;

    private static final Map<Path, ReentrantLock> MIRROR_LOCKS = new ConcurrentHashMap<>();

    private final Path root;
    private final Map<String, String> environment;
    private final ShellExecutor shell = new ShellExecutor();
    private final GitDirs gitDirs = new GitDirs(this::readConfig);
    private final Map<Integer, FileChannel> claims = new ConcurrentHashMap<>();

    WorkspaceProvisioner(Path root) {
        this(root, Map.of());
    }

    /** @param environment variables set for every command, on top of the runner's own */
    WorkspaceProvisioner(Path root, Map<String, String> environment) {
        this.root = Objects.requireNonNull(root, "root").toAbsolutePath().normalize();
        this.environment = Map.copyOf(environment);
    }

    static Path slotPath(Path root, int slot) {
        return root.toAbsolutePath().normalize().resolve("slots").resolve(Integer.toString(slot));
    }

    Path mirrorPath(String repository) {
        return root.resolve("mirrors").resolve(hash(repository));
    }

    Path logPath(int slot) {
        return root.resolve("logs").resolve("slot-" + slot + ".log");
    }

    private Path basePath(int slot) {
        return root.resolve("slots").resolve(slot + ".base");
    }

    private Path markerPath(int slot) {
        return root.resolve("slots").resolve(slot + ".json");
    }

    @Override
    public boolean isCurrent(int slot, String workspace, Spec spec) {
        Path marker = markerPath(slot);
        if (!Files.isRegularFile(marker)
                || !Files.isRegularFile(slotPath(root, slot).resolve(".git"))) {
            return false;
        }
        try {
            return Json.mapper().readTree(Files.readString(marker)).equals(marker(workspace, spec));
        } catch (IOException | RuntimeException e) {
            return false;
        }
    }

    @Override
    public int killLeftovers(int slot) throws InterruptedException {
        try {
            Files.createDirectories(root.resolve("slots"));
            // The lock of a killed runner is free: while it is held, the processes in the slot are not leftovers.
            claim(slot);
        } catch (ProvisionException e) {
            return 0;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return SlotProcesses.kill(slotPath(root, slot), KILL_GRACE);
    }

    @Override
    public void provision(int slot, String workspace, Spec spec) throws ProvisionException, InterruptedException {
        try {
            Files.createDirectories(root.resolve("slots"));
            Files.createDirectories(root.resolve("mirrors"));
            Files.createDirectories(root.resolve("logs"));
            claim(slot);
            try (OutputStream log = new MaskingOutputStream(Files.newOutputStream(logPath(slot)))) {
                Files.deleteIfExists(markerPath(slot));
                Files.deleteIfExists(basePath(slot));
                Path dir = slotPath(root, slot);
                remove(dir);
                Path mirror = mirrorPath(spec.repository());
                locked(mirror, () -> {
                    createMirror(mirror, spec.repository(), log);
                    restoreShared(mirror, spec);
                    git(log, mirror, "fetch", "--prune", "--no-recurse-submodules", "origin");
                });
                checkout(mirror, dir, spec, log);
                submodules(mirror, dir, spec.submodules(), log);
                String base = head(log, dir);
                int n = 0;
                for (String command : spec.setupCommands()) {
                    run(log, "setup command " + ++n + " `" + command + "`", dir, null, List.of("bash", "-lc", command));
                }
                Files.writeString(basePath(slot), base);
                Files.writeString(markerPath(slot), Json.write(marker(workspace, spec), false));
            }
        } catch (IOException | UncheckedIOException e) {
            // An interrupt closes a channel in use: that is a shutdown, not a broken slot.
            if (Thread.interrupted()) {
                throw new InterruptedException();
            }
            throw new ProvisionException("provisioning failed: " + e, e);
        }
    }

    @Override
    public Optional<Work> keep(int slot, Spec spec, String branch, String fallbackBranch)
            throws ProvisionException, InterruptedException {
        try {
            if (!Files.isRegularFile(basePath(slot))) {
                return Optional.empty();
            }
            claim(slot);
            try (OutputStream log = appendLog(slot)) {
                return keep(slot, spec, branch, fallbackBranch, log);
            }
        } catch (IOException | UncheckedIOException e) {
            if (Thread.interrupted()) {
                throw new InterruptedException();
            }
            throw new ProvisionException("keeping the work failed: " + e, e);
        }
    }

    private Optional<Work> keep(int slot, Spec spec, String branch, String fallbackBranch, OutputStream log)
            throws IOException, ProvisionException, InterruptedException {
        Path dir = slotPath(root, slot);
        restore(log, dir, spec);
        String base = Files.readString(basePath(slot)).strip();
        Path excludes = Files.createTempFile(root.resolve("slots"), "exclude-", ".tmp");
        try {
            Files.write(excludes, spec.cachePaths());
            String commit = snapshot(log, dir, excludes);
            // Changed files, or commits that the base does not have.
            boolean changed = !commit.equals(head(log, dir))
                    || !query(log, dir, "rev-list", "-n", "1", commit, "^" + base, "--")
                            .isBlank();
            List<SubmoduleWork> submodules = new ArrayList<>();
            submoduleWork(log, dir, base, "", excludes, submodules);
            if (!changed && submodules.isEmpty()) {
                return Optional.empty();
            }
            String pushed = null;
            if (changed && branch != null && spec.pushRemote() != null) {
                if (push(log, dir, spec.pushRemote(), commit, branch)) {
                    pushed = branch;
                } else if (push(log, dir, spec.pushRemote(), commit, fallbackBranch)) {
                    pushed = fallbackBranch;
                }
            }
            Path diff = null;
            // A submodule's commits are in no branch of the superproject: they are always in the diff.
            if ((changed && pushed == null) || !submodules.isEmpty()) {
                Files.createDirectories(root.resolve("kept"));
                diff = Files.createTempFile(root.resolve("kept"), "slot-" + slot + "-", ".diff");
                try (OutputStream out = Files.newOutputStream(diff)) {
                    if (changed && pushed == null) {
                        diff(log, out, dir, base, commit, "");
                    }
                    for (SubmoduleWork work : submodules) {
                        diff(log, out, work.dir(), work.base(), work.commit(), work.path() + "/");
                    }
                }
                // Commits that cancel out leave no difference.
                if (Files.size(diff) == 0) {
                    Files.delete(diff);
                    diff = null;
                }
            }
            return pushed == null && diff == null ? Optional.empty() : Optional.of(new Work(pushed, diff));
        } finally {
            Files.deleteIfExists(excludes);
        }
    }

    @Override
    public void remove(int slot) throws ProvisionException, InterruptedException {
        try {
            Files.createDirectories(root.resolve("slots"));
            claim(slot);
            Files.deleteIfExists(markerPath(slot));
            Files.deleteIfExists(basePath(slot));
            remove(slotPath(root, slot));
        } catch (IOException | UncheckedIOException e) {
            if (Thread.interrupted()) {
                throw new InterruptedException();
            }
            throw new ProvisionException("removing the slot failed: " + e, e);
        }
    }

    @Override
    public void clean(int slot, Spec spec) throws ProvisionException, InterruptedException {
        try {
            claim(slot);
            try (OutputStream log = appendLog(slot)) {
                Path dir = slotPath(root, slot);
                Path mirror = mirrorPath(spec.repository());
                restore(log, dir, spec);
                removeStaleLocks(log, dir);
                // Until the reset is over the tree is neither the old base nor the new one: nothing to keep from it.
                Files.deleteIfExists(basePath(slot));
                String[] commit = new String[1];
                locked(mirror, () -> {
                    git(log, mirror, "fetch", "--prune", "--no-recurse-submodules", "origin");
                    commit[0] = resolve(mirror, spec.baseRef(), log);
                });
                git(log, dir, "reset", "-q", "--hard");
                if (spec.sparsePaths().isEmpty()) {
                    // A task may have narrowed the cone.
                    git(log, dir, "sparse-checkout", "disable");
                } else {
                    sparseCheckout(log, dir, spec.sparsePaths());
                }
                git(log, dir, "checkout", "-q", "--force", "--detach", commit[0]);
                // The new tree may have submodules where the old index had none.
                restoreSubmodules(log, dir);
                submodules(mirror, dir, spec.submodules(), log);
                git(log, dir, "submodule", "--quiet", "foreach", "--recursive", "git reset -q --hard");
                // Clean last: a directory dropped by the new base is untracked only after the checkout.
                List<String> args = new ArrayList<>(List.of("clean", "-ffdxq"));
                for (String path : spec.cachePaths()) {
                    args.add("-e");
                    args.add(path);
                }
                git(log, dir, args.toArray(String[]::new));
                for (String path : submodulePaths(log, dir)) {
                    git(log, dir.resolve(path), args.toArray(String[]::new));
                }
                Files.writeString(basePath(slot), commit[0]);
            }
        } catch (IOException | UncheckedIOException e) {
            if (Thread.interrupted()) {
                throw new InterruptedException();
            }
            throw new ProvisionException("cleaning failed: " + e, e);
        }
    }

    private OutputStream appendLog(int slot) throws IOException {
        Files.createDirectories(root.resolve("logs"));
        return new MaskingOutputStream(
                Files.newOutputStream(logPath(slot), StandardOpenOption.CREATE, StandardOpenOption.APPEND));
    }

    /**
     * Makes a used slot and its shared repository fit for git again: {@link #verify} and {@link GitDirs}. To be called
     * before any git command in the slot.
     */
    private void restore(OutputStream log, Path dir, Spec spec)
            throws IOException, ProvisionException, InterruptedException {
        Path admin = verify(dir);
        // The shared repository the slot is in, which is not the spec's when the pool changed its URL.
        Path mirror =
                root.resolve("mirrors").resolve(admin.getParent().getParent().getFileName());
        locked(mirror, () -> restoreShared(mirror, spec));
        gitDirs.restoreWorktree(admin, dir.toRealPath());
        restoreSubmodules(log, dir);
    }

    private void restoreShared(Path mirror, Spec spec) throws IOException, ProvisionException, InterruptedException {
        String name = mirror.getFileName().toString();
        String url = hash(spec.repository()).equals(name) ? spec.repository() : null;
        gitDirs.restoreShared(mirror, url, origin -> hash(origin).equals(name));
    }

    /**
     * Restores the repositories of the submodules in the index, nested ones included. A task may have replaced the
     * {@code .git} of one, which git would then take its config and hooks from.
     */
    private void restoreSubmodules(OutputStream log, Path dir)
            throws IOException, ProvisionException, InterruptedException {
        Path slot = dir.toRealPath();
        Path admin = verify(dir);
        List<Path> trees = new ArrayList<>(List.of(slot));
        while (!trees.isEmpty()) {
            Path tree = trees.removeLast();
            for (String entry : query(log, tree, "ls-files", "-s", "-z").split("\0")) {
                if (!entry.startsWith("160000 ")) {
                    continue;
                }
                Path sub = tree.resolve(entry.substring(entry.indexOf('\t') + 1));
                Path link = sub.resolve(".git");
                if (Files.isSymbolicLink(sub) || !Files.exists(link, LinkOption.NOFOLLOW_LINKS)) {
                    continue;
                }
                Path gitDir = linkedGitDir(sub, link);
                if (gitDir == null) {
                    // The submodule update makes a new one.
                    Files.delete(link);
                    continue;
                }
                // Those under modules are done already.
                if (!gitDir.startsWith(admin.resolve("modules"))) {
                    if (!gitDir.startsWith(slot)) {
                        throw new ProvisionException("the submodule " + sub + " has its repository outside the slot");
                    }
                    gitDirs.restoreRepository(gitDir, slot);
                }
                trees.add(sub);
            }
        }
    }

    /** The git directory that {@code link}, the {@code .git} of {@code tree}, is or names; null when it is neither. */
    private static Path linkedGitDir(Path tree, Path link) throws IOException {
        if (Files.isDirectory(link, LinkOption.NOFOLLOW_LINKS)) {
            return link.toRealPath();
        }
        if (!Files.isRegularFile(link, LinkOption.NOFOLLOW_LINKS)) {
            return null;
        }
        String content = Files.readString(link).strip();
        if (!content.startsWith("gitdir: ")) {
            return null;
        }
        Path gitDir = tree.resolve(content.substring("gitdir: ".length()));
        return Files.isDirectory(gitDir) ? gitDir.toRealPath() : null;
    }

    /** The entries of one config file, without the files it includes; nothing when git cannot read it. */
    private Map<String, String> readConfig(Path file) throws ProvisionException, InterruptedException {
        String listed;
        try {
            listed = query(
                    OutputStream.nullOutputStream(),
                    root,
                    "config",
                    "--file",
                    file.toString(),
                    "--no-includes",
                    "--list",
                    "-z");
        } catch (ProvisionException e) {
            return Map.of();
        }
        Map<String, String> entries = new LinkedHashMap<>();
        for (String entry : listed.split("\0")) {
            int end = entry.indexOf('\n');
            if (end > 0) {
                entries.put(entry.substring(0, end), entry.substring(end + 1));
            }
        }
        return entries;
    }

    /**
     * Fails unless the slot is still a worktree of a shared repository of this root. Without its {@code .git} link, git
     * would work on whatever repository contains the root.
     *
     * @return the administrative directory of the slot
     */
    private Path verify(Path dir) throws IOException, ProvisionException {
        Path link = dir.resolve(".git");
        if (Files.isRegularFile(link, LinkOption.NOFOLLOW_LINKS)) {
            Path admin = linkedGitDir(dir, link);
            if (admin != null) {
                // Only <root>/mirrors/<hash>/worktrees/<name>.
                Path mirrors = root.resolve("mirrors").toRealPath();
                if (admin.startsWith(mirrors)
                        && admin.getNameCount() == mirrors.getNameCount() + 3
                        && admin.getParent().endsWith("worktrees")) {
                    return admin;
                }
            }
        }
        throw new ProvisionException("the slot " + dir + " is no longer a worktree of its shared repository");
    }

    /** A killed git command leaves its lock behind; no run is active any more. */
    private void removeStaleLocks(OutputStream log, Path dir)
            throws IOException, ProvisionException, InterruptedException {
        Path gitDir = gitDir(log, dir);
        Files.deleteIfExists(gitDir.resolve("index.lock"));
        Files.deleteIfExists(gitDir.resolve("HEAD.lock"));
        for (String path : submodulePaths(log, dir)) {
            Files.deleteIfExists(gitDir(log, dir.resolve(path)).resolve("index.lock"));
        }
    }

    private Path gitDir(OutputStream log, Path dir) throws ProvisionException, InterruptedException {
        return Path.of(query(log, dir, "rev-parse", "--absolute-git-dir").strip());
    }

    private String head(OutputStream log, Path dir) throws ProvisionException, InterruptedException {
        return query(log, dir, "rev-parse", "--verify", "HEAD").strip();
    }

    /** The initialised submodules, nested ones included. */
    private List<String> submodulePaths(OutputStream log, Path dir) throws ProvisionException, InterruptedException {
        return query(log, dir, "submodule", "--quiet", "foreach", "--recursive", "echo \"$displaypath\"")
                .lines()
                .toList();
    }

    /**
     * A commit of the tree as it is, on top of HEAD; HEAD itself when nothing is modified or new. It is built in a copy of
     * the index, which keeps the sparse checkout bits.
     */
    private String snapshot(OutputStream log, Path dir, Path excludes)
            throws IOException, ProvisionException, InterruptedException {
        Path gitDir = gitDir(log, dir);
        Path index = gitDir.resolve("taskplan-index");
        Files.copy(gitDir.resolve("index"), index, StandardCopyOption.REPLACE_EXISTING);
        Consumer<Map<String, String>> env = variables -> {
            variables.put("GIT_INDEX_FILE", index.toString());
            variables.put("GIT_AUTHOR_NAME", "taskplan runner");
            variables.put("GIT_AUTHOR_EMAIL", "runner@taskplan.invalid");
            variables.put("GIT_COMMITTER_NAME", "taskplan runner");
            variables.put("GIT_COMMITTER_EMAIL", "runner@taskplan.invalid");
        };
        try {
            List<String> add = gitCommand("-c", "core.excludesFile=" + excludes, "add", "--sparse", "-A");
            run(log, "git add", dir, null, add, env);
            String tree = query(log, dir, env, "write-tree").strip();
            String head = head(log, dir);
            if (tree.equals(query(log, dir, "rev-parse", head + "^{tree}").strip())) {
                return head;
            }
            return query(log, dir, env, "commit-tree", tree, "-p", head, "-m", "Uncommitted work of a task run")
                    .strip();
        } finally {
            Files.deleteIfExists(index);
        }
    }

    /** A changed submodule. */
    private record SubmoduleWork(String path, Path dir, String base, String commit) {}

    /** Adds the submodules of {@code dir}, and theirs, that differ from what {@code base} records for them. */
    private void submoduleWork(
            OutputStream log, Path dir, String base, String prefix, Path excludes, List<SubmoduleWork> out)
            throws IOException, ProvisionException, InterruptedException {
        List<String> paths = query(log, dir, "submodule", "--quiet", "foreach", "echo \"$sm_path\"")
                .lines()
                .toList();
        for (String path : paths) {
            Path sub = dir.resolve(path);
            String recorded;
            try {
                recorded = query(log, dir, "rev-parse", "--verify", base + ":" + path)
                        .strip();
            } catch (ProvisionException e) {
                // Added by the task: everything in it is new.
                recorded = query(log, sub, "hash-object", "-t", "tree", "/dev/null")
                        .strip();
            }
            String commit = snapshot(log, sub, excludes);
            if (!commit.equals(recorded)) {
                out.add(new SubmoduleWork(prefix + path, sub, recorded, commit));
            }
            submoduleWork(log, sub, recorded, prefix + path + "/", excludes, out);
        }
    }

    private void diff(OutputStream log, OutputStream out, Path dir, String from, String to, String prefix)
            throws ProvisionException, InterruptedException {
        List<String> command = gitCommand(
                "diff",
                "--binary",
                "--no-color",
                "--no-ext-diff",
                "--no-textconv",
                "--submodule=short",
                "--src-prefix=a/" + prefix,
                "--dst-prefix=b/" + prefix,
                from,
                to,
                "--");
        run(log, "git diff", dir, out, command);
    }

    /** False when the remote cannot be reached or refuses, as for a branch that already holds other work. */
    private boolean push(OutputStream log, Path dir, String remote, String commit, String branch)
            throws InterruptedException {
        try {
            git(log, dir, "push", "--no-verify", "--", remote, commit + ":refs/heads/" + branch);
            return true;
        } catch (ProvisionException e) {
            return false;
        }
    }

    @Override
    public void close() throws IOException {
        for (FileChannel channel : claims.values()) {
            channel.close();
        }
        claims.clear();
    }

    private static ObjectNode marker(String workspace, Spec spec) {
        ObjectNode marker = Json.mapper().createObjectNode();
        marker.put("workspace", workspace);
        marker.put("repository", spec.repository());
        spec.sparsePaths().forEach(marker.putArray("sparsePaths")::add);
        if (spec.submodules() != null) {
            marker.set("submodules", spec.submodules());
        }
        return marker;
    }

    /** Takes the slot directory for the lifetime of this provisioner. */
    private void claim(int slot) throws IOException, ProvisionException {
        if (claims.containsKey(slot)) {
            return;
        }
        FileChannel channel = lockFile(root.resolve("slots").resolve(slot + ".lock"));
        FileLock lock;
        try {
            lock = channel.tryLock();
        } catch (OverlappingFileLockException e) {
            lock = null;
        }
        if (lock == null) {
            channel.close();
            throw new ProvisionException("slot directory " + slotPath(root, slot)
                    + " is used by another runner: give each runner its own --root");
        }
        claims.put(slot, channel);
    }

    private static FileChannel lockFile(Path file) throws IOException {
        return FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
    }

    private interface Step {
        void run() throws IOException, ProvisionException, InterruptedException;
    }

    /** Runs the step as the only writer of the shared repository, among threads and processes. */
    private static void locked(Path mirror, Step step) throws IOException, ProvisionException, InterruptedException {
        ReentrantLock local = MIRROR_LOCKS.computeIfAbsent(mirror, path -> new ReentrantLock());
        local.lockInterruptibly();
        // Closing the channel releases its lock.
        try (FileChannel channel = lockFile(mirror.resolveSibling(mirror.getFileName() + ".lock"))) {
            channel.lock();
            step.run();
        } finally {
            local.unlock();
        }
    }

    private void createMirror(Path mirror, String repository, OutputStream log)
            throws IOException, ProvisionException, InterruptedException {
        if (Files.isDirectory(mirror)) {
            return;
        }
        // Renamed into place when complete, so that an interrupted creation leaves no half-configured repository.
        Path tmp = mirror.resolveSibling(mirror.getFileName() + ".tmp");
        GitDirs.delete(tmp);
        git(log, root, "init", "--bare", tmp.toString());
        // Not clone --mirror: see slot.sh.
        git(log, tmp, "remote", "add", "--", "origin", repository);
        config(log, tmp, "remote.origin.promisor", "true");
        config(log, tmp, "remote.origin.partialclonefilter", "blob:none");
        config(log, tmp, "gc.auto", "0");
        config(log, tmp, "maintenance.auto", "false");
        config(log, tmp, "repack.writeBitmaps", "false");
        config(log, tmp, "core.repositoryFormatVersion", "1");
        config(log, tmp, "extensions.worktreeConfig", "true");
        config(log, tmp, "--unset", "core.bare");
        config(log, tmp, "--worktree", "core.bare", "true");
        Files.move(tmp, mirror, StandardCopyOption.ATOMIC_MOVE);
    }

    private void checkout(Path mirror, Path dir, Spec spec, OutputStream log)
            throws IOException, ProvisionException, InterruptedException {
        String[] commit = new String[1];
        locked(mirror, () -> {
            commit[0] = resolve(mirror, spec.baseRef(), log);
            git(log, mirror, "worktree", "prune");
            git(log, mirror, "worktree", "add", "--detach", "--no-checkout", dir.toString(), commit[0]);
        });
        if (!spec.sparsePaths().isEmpty()) {
            sparseCheckout(log, dir, spec.sparsePaths());
        }
        git(log, dir, "checkout", "--detach", commit[0]);
    }

    private void sparseCheckout(OutputStream log, Path dir, List<String> paths)
            throws ProvisionException, InterruptedException {
        List<String> args = new ArrayList<>(List.of("sparse-checkout", "set", "--cone"));
        for (String path : paths) {
            if (path.startsWith("-")) {
                throw new ProvisionException("invalid sparse path " + path);
            }
            args.add(path);
        }
        git(log, dir, args.toArray(String[]::new));
    }

    /** The commit of a branch of the remote, else of a tag or commit id. */
    private String resolve(Path mirror, String baseRef, OutputStream log)
            throws ProvisionException, InterruptedException {
        try {
            return query(log, mirror, "rev-parse", "--verify", "--end-of-options", "origin/" + baseRef + "^{commit}")
                    .strip();
        } catch (ProvisionException e) {
            return query(log, mirror, "rev-parse", "--verify", "--end-of-options", baseRef + "^{commit}")
                    .strip();
        }
    }

    /**
     * Initialises the wanted submodules that are inside the cone. Objects come from one full repository per submodule URL,
     * next to the shared repository, borrowed through alternates.
     */
    private void submodules(Path mirror, Path dir, JsonNode wanted, OutputStream log)
            throws IOException, ProvisionException, InterruptedException {
        if (wanted == null || !Files.isRegularFile(dir.resolve(".gitmodules"))) {
            return;
        }
        String declared = query(log, dir, "config", "-f", ".gitmodules", "--get-regexp", "^submodule\\..*\\.path$");
        for (String line : declared.lines().toList()) {
            int space = line.indexOf(' ');
            String name = line.substring("submodule.".length(), space - ".path".length());
            String path = line.substring(space + 1);
            if (!selected(wanted, name, path)) {
                continue;
            }
            // Outside the cone the gitlink has the skip-worktree bit (tag S); not in the tree there is no entry.
            if (!query(log, dir, "ls-files", "-t", "--", path).startsWith("H")) {
                continue;
            }
            locked(mirror, () -> {
                git(log, dir, "submodule", "init", "--", path);
                // init keeps a URL the shared config already has: sync follows a changed one.
                git(log, dir, "submodule", "sync", "--", path);
            });
            String url = query(log, dir, "config", "submodule." + name + ".url").strip();
            Path reference = mirror.resolve("taskplan-submodules").resolve(hash(url) + ".git");
            locked(mirror, () -> {
                if (!Files.isDirectory(reference)) {
                    Path tmp = reference.resolveSibling(reference.getFileName() + ".tmp");
                    GitDirs.delete(tmp);
                    Files.createDirectories(tmp.getParent());
                    git(log, mirror, "clone", "--bare", "--", url, tmp.toString());
                    Files.move(tmp, reference, StandardCopyOption.ATOMIC_MOVE);
                }
            });
            git(log, dir, "submodule", "update", "--force", "--reference", reference.toString(), "--", path);
            git(log, dir.resolve(path), "submodule", "update", "--init", "--recursive", "--force");
        }
    }

    private static boolean selected(JsonNode wanted, String name, String path) {
        if (!wanted.isArray()) {
            return "all".equals(wanted.asString());
        }
        for (JsonNode entry : wanted) {
            if (entry.asString().equals(name) || entry.asString().equals(path)) {
                return true;
            }
        }
        return false;
    }

    /** Deletes the slot and its administrative directory in the shared repository it was added to. */
    private void remove(Path dir) throws IOException, ProvisionException, InterruptedException {
        Path link = dir.resolve(".git");
        Path admin = null;
        if (Files.isRegularFile(link, LinkOption.NOFOLLOW_LINKS)) {
            String content = Files.readString(link).strip();
            if (content.startsWith("gitdir: ")) {
                admin = dir.resolve(content.substring("gitdir: ".length())).normalize();
            }
        }
        GitDirs.delete(dir);
        // Only <root>/mirrors/<hash>/worktrees/<name>: setup commands could have rewritten the link.
        if (admin != null
                && admin.startsWith(root.resolve("mirrors"))
                && admin.getNameCount() == root.getNameCount() + 4
                && admin.getParent().endsWith("worktrees")) {
            Path stale = admin;
            locked(admin.getParent().getParent(), () -> GitDirs.delete(stale));
        }
    }

    private void config(OutputStream log, Path repository, String... args)
            throws ProvisionException, InterruptedException {
        List<String> command = new ArrayList<>(List.of("config"));
        command.addAll(List.of(args));
        git(log, repository, command.toArray(String[]::new));
    }

    private void git(OutputStream log, Path dir, String... args) throws ProvisionException, InterruptedException {
        run(log, "git " + args[0], dir, null, gitCommand(args));
    }

    /** The standard output of a git command; its stderr goes to the log. */
    private String query(OutputStream log, Path dir, String... args) throws ProvisionException, InterruptedException {
        return query(log, dir, variables -> {}, args);
    }

    private String query(OutputStream log, Path dir, Consumer<Map<String, String>> env, String... args)
            throws ProvisionException, InterruptedException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        run(log, "git " + args[0], dir, out, gitCommand(args), env);
        return out.toString(StandardCharsets.UTF_8);
    }

    private static List<String> gitCommand(String... args) {
        // git hands -c on to the git commands it starts itself, such as those of submodule update.
        List<String> command = new ArrayList<>(List.of(
                "git",
                "-c",
                "submodule.recurse=false",
                "-c",
                "core.hooksPath=/dev/null",
                "-c",
                "core.fsmonitor=false"));
        command.addAll(List.of(args));
        return command;
    }

    /**
     * Runs one command and logs it. With {@code out}, stdout goes there and stderr to the log; else both go to the log.
     *
     * @throws ProvisionException unless it exits 0 in time
     */
    private void run(OutputStream log, String step, Path dir, OutputStream out, List<String> argv)
            throws ProvisionException, InterruptedException {
        run(log, step, dir, out, argv, variables -> {});
    }

    private void run(
            OutputStream log,
            String step,
            Path dir,
            OutputStream out,
            List<String> argv,
            Consumer<Map<String, String>> extraEnvironment)
            throws ProvisionException, InterruptedException {
        ByteArrayOutputStream errors = new ByteArrayOutputStream();
        try {
            log.write(("$ " + String.join(" ", argv) + "\n").getBytes(StandardCharsets.UTF_8));
            ShellExecutor.Execution execution = shell.start(
                    argv,
                    dir,
                    env -> {
                        prepare(env);
                        extraEnvironment.accept(env);
                    },
                    new byte[0],
                    STEP_TIMEOUT,
                    out == null ? log : out,
                    out == null ? null : errors);
            ShellExecutor.Result result;
            try {
                result = execution.await();
            } catch (InterruptedException e) {
                // await canceled the run: wait until its processes are gone.
                execution.await();
                throw e;
            }
            errors.writeTo(log);
            if (result.outcome() != ShellExecutor.Outcome.EXITED || result.exitCode() != 0) {
                String tail = (out == null ? result.tail() : errors.toString(StandardCharsets.UTF_8)).strip();
                String end = result.outcome() == ShellExecutor.Outcome.TIMEOUT
                        ? "timed out after " + STEP_TIMEOUT
                        : "exit code " + result.exitCode();
                // Masked before it is cut, which could split a URL.
                tail = MaskingOutputStream.mask(tail);
                throw new ProvisionException(MaskingOutputStream.mask(step) + " failed (" + end + ")"
                        + (tail.isEmpty() ? "" : ": " + tail.substring(Math.max(0, tail.length() - MESSAGE_TAIL))));
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private void prepare(Map<String, String> env) {
        RunEnvironment.scrub(env);
        env.keySet().removeAll(List.of("GIT_DIR", "GIT_WORK_TREE", "GIT_INDEX_FILE"));
        env.put("GIT_TERMINAL_PROMPT", "0");
        // A task could put a replace ref in the shared repository, to have other commits checked out than named.
        env.put("GIT_NO_REPLACE_OBJECTS", "1");
        env.putAll(environment);
    }

    private static String hash(String value) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest, 0, 8);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
