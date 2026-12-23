package org.taskplan.cli.runner;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;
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
 * &lt;root&gt;/logs/slot-&lt;n&gt;.log           the output of the last provisioning
 * </pre>
 *
 * <p>Writers of a shared repository (fetch, its config, its worktrees) hold a lock on {@code mirrors/<hash>.lock}, against
 * other slots and other runner processes. A slot directory belongs to one runner process at a time.
 *
 * <p>git and the setup commands run as the runner's user, not in a sandbox, without the runner's {@code TASKPLAN_*}
 * variables: the pool template is administrator configuration.
 */
final class WorkspaceProvisioner implements Provisioner {

    /** The longest one git command or setup command may run. */
    static final Duration STEP_TIMEOUT = Duration.ofHours(1);

    /** How much of the output of a failed step goes into the message. */
    private static final int MESSAGE_TAIL = 1000;

    private static final Map<Path, ReentrantLock> MIRROR_LOCKS = new ConcurrentHashMap<>();

    private final Path root;
    private final Map<String, String> environment;
    private final ShellExecutor shell = new ShellExecutor();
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
    public void provision(int slot, String workspace, Spec spec) throws ProvisionException, InterruptedException {
        try {
            Files.createDirectories(root.resolve("slots"));
            Files.createDirectories(root.resolve("mirrors"));
            Files.createDirectories(root.resolve("logs"));
            claim(slot);
            try (OutputStream log = Files.newOutputStream(logPath(slot))) {
                Files.deleteIfExists(markerPath(slot));
                Path dir = slotPath(root, slot);
                remove(dir);
                Path mirror = mirrorPath(spec.repository());
                locked(mirror, () -> {
                    createMirror(mirror, spec.repository(), log);
                    git(log, mirror, "fetch", "--prune", "--no-recurse-submodules", "origin");
                });
                checkout(mirror, dir, spec, log);
                submodules(mirror, dir, spec.submodules(), log);
                int n = 0;
                for (String command : spec.setupCommands()) {
                    run(log, "setup command " + ++n + " `" + command + "`", dir, null, List.of("bash", "-lc", command));
                }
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
        delete(tmp);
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
            List<String> args = new ArrayList<>(List.of("sparse-checkout", "set", "--cone"));
            for (String path : spec.sparsePaths()) {
                if (path.startsWith("-")) {
                    throw new ProvisionException("invalid sparse path " + path);
                }
                args.add(path);
            }
            git(log, dir, args.toArray(String[]::new));
        }
        git(log, dir, "checkout", "--detach", commit[0]);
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
                    delete(tmp);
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
        delete(dir);
        // Only <root>/mirrors/<hash>/worktrees/<name>: setup commands could have rewritten the link.
        if (admin != null
                && admin.startsWith(root.resolve("mirrors"))
                && admin.getNameCount() == root.getNameCount() + 4
                && admin.getParent().endsWith("worktrees")) {
            Path stale = admin;
            locked(admin.getParent().getParent(), () -> delete(stale));
        }
    }

    /** Deletes a tree without following links, including read-only directories (some build caches). */
    private static void delete(Path path) throws IOException {
        if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
            return;
        }
        Files.walkFileTree(path, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attributes) {
                dir.toFile().setWritable(true);
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attributes) throws IOException {
                Files.delete(file);
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult postVisitDirectory(Path dir, IOException failure) throws IOException {
                if (failure != null) {
                    throw failure;
                }
                Files.delete(dir);
                return FileVisitResult.CONTINUE;
            }
        });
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
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        run(log, "git " + args[0], dir, out, gitCommand(args));
        return out.toString(StandardCharsets.UTF_8);
    }

    private static List<String> gitCommand(String... args) {
        List<String> command = new ArrayList<>(List.of("git", "-c", "submodule.recurse=false"));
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
        ByteArrayOutputStream errors = new ByteArrayOutputStream();
        try {
            log.write(("$ " + String.join(" ", argv) + "\n").getBytes(StandardCharsets.UTF_8));
            ShellExecutor.Execution execution = shell.start(
                    argv,
                    dir,
                    this::prepare,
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
                throw new ProvisionException(step + " failed (" + end + ")"
                        + (tail.isEmpty() ? "" : ": " + tail.substring(Math.max(0, tail.length() - MESSAGE_TAIL))));
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private void prepare(Map<String, String> env) {
        env.keySet()
                .removeIf(name -> name.startsWith("TASKPLAN_")
                        || name.equals("GIT_DIR")
                        || name.equals("GIT_WORK_TREE")
                        || name.equals("GIT_INDEX_FILE"));
        env.put("GIT_TERMINAL_PROMPT", "0");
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
