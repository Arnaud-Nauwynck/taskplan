package org.taskplan.cli.runner;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;
import org.taskplan.cli.runner.Provisioner.ProvisionException;

/**
 * Takes out of a git directory what a task may have left there to run commands later, in other tasks or other slots:
 * hooks, and every config entry that is not one the runner relies on. The config files are written anew, never edited.
 */
final class GitDirs {

    /** The entries of a config file, as {@code git config --list} gives them, the last value of a key winning. */
    @FunctionalInterface
    interface ConfigReader {
        Map<String, String> read(Path file) throws ProvisionException, InterruptedException;
    }

    private static final Set<String> BOOLEANS = Set.of("true", "false");

    /** Of what {@code git init} probes on the file system. */
    private static final List<String> PROBED =
            List.of("core.filemode", "core.ignorecase", "core.precomposeunicode", "core.symlinks");

    private final ConfigReader reader;

    GitDirs(ConfigReader reader) {
        this.reader = reader;
    }

    /**
     * The shared repository of one URL.
     *
     * @param url the URL of {@code origin}, or null to keep the one that the directory is named after
     */
    void restoreShared(Path mirror, String url, Predicate<String> namesMirror)
            throws IOException, ProvisionException, InterruptedException {
        Map<String, String> old = read(mirror.resolve("config"));
        String origin = url != null ? url : old.get("remote.origin.url");
        Map<String, String> config = new LinkedHashMap<>();
        config.put("core.repositoryformatversion", "1");
        keepProbed(old, config);
        keepIf(old, config, "extensions.objectformat", Set.of("sha1", "sha256")::contains);
        config.put("extensions.worktreeconfig", "true");
        if (origin != null && namesMirror.test(origin)) {
            config.put("remote.origin.url", origin);
        }
        config.put("remote.origin.fetch", "+refs/heads/*:refs/remotes/origin/*");
        config.put("remote.origin.promisor", "true");
        config.put("remote.origin.partialclonefilter", "blob:none");
        config.put("gc.auto", "0");
        config.put("maintenance.auto", "false");
        config.put("repack.writebitmaps", "false");
        keepSubmodules(old, config);
        clear(mirror);
        write(mirror.resolve("config"), config);
        restoreWorktreeConfig(mirror);
    }

    /**
     * The administrative directory of one slot in its shared repository, with the repositories of its submodules.
     *
     * @param slot the slot directory
     */
    void restoreWorktree(Path admin, Path slot) throws IOException, ProvisionException, InterruptedException {
        clear(admin);
        // Where the shared directory is: a changed one would bring its own config and hooks.
        replace(admin.resolve("commondir"), "../..\n");
        restoreWorktreeConfig(admin);
        restoreModules(admin.resolve("modules"), slot);
    }

    /**
     * The repository of a submodule, or one that a task made inside the slot.
     *
     * @param slot the slot directory, the only place its work tree may be
     */
    void restoreRepository(Path gitDir, Path slot) throws IOException, ProvisionException, InterruptedException {
        Map<String, String> old = read(gitDir.resolve("config"));
        Map<String, String> config = new LinkedHashMap<>();
        for (String key : List.of("core.repositoryformatversion", "core.logallrefupdates")) {
            keepIf(old, config, key, value -> value.matches("[0-9]+|true|false|always"));
        }
        keepProbed(old, config);
        keepIf(old, config, "core.bare", BOOLEANS::contains);
        keepIf(
                old,
                config,
                "core.worktree",
                value -> gitDir.resolve(value).normalize().startsWith(slot));
        keepIf(old, config, "extensions.objectformat", Set.of("sha1", "sha256")::contains);
        keepIf(old, config, "extensions.worktreeconfig", BOOLEANS::contains);
        keepIf(old, config, "remote.origin.url", value -> true);
        keepIf(old, config, "remote.origin.fetch", value -> true);
        keepSubmodules(old, config);
        clear(gitDir);
        delete(gitDir.resolve("commondir"));
        write(gitDir.resolve("config"), config);
        restoreWorktreeConfig(gitDir);
        restoreModules(gitDir.resolve("modules"), slot);
    }

    /** The repositories below a {@code modules} directory; a submodule name may have several levels. */
    private void restoreModules(Path dir, Path slot) throws IOException, ProvisionException, InterruptedException {
        if (Files.isSymbolicLink(dir)) {
            Files.delete(dir);
        }
        if (!Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) {
            return;
        }
        List<Path> entries = new ArrayList<>();
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(dir)) {
            stream.forEach(entries::add);
        }
        for (Path entry : entries) {
            if (Files.exists(entry.resolve("HEAD"), LinkOption.NOFOLLOW_LINKS) && !Files.isSymbolicLink(entry)) {
                restoreRepository(entry, slot);
            } else {
                restoreModules(entry, slot);
            }
        }
    }

    /** The hooks and the attributes, which name the filters to run. */
    private static void clear(Path gitDir) throws IOException {
        delete(gitDir.resolve("hooks"));
        Path info = gitDir.resolve("info");
        if (Files.isSymbolicLink(info)) {
            Files.delete(info);
        }
        delete(info.resolve("attributes"));
    }

    private void restoreWorktreeConfig(Path gitDir) throws IOException, ProvisionException, InterruptedException {
        Path file = gitDir.resolve("config.worktree");
        if (!Files.exists(file, LinkOption.NOFOLLOW_LINKS)) {
            return;
        }
        Map<String, String> old = read(file);
        Map<String, String> config = new LinkedHashMap<>();
        for (String key : List.of("core.bare", "core.sparsecheckout", "core.sparsecheckoutcone", "index.sparse")) {
            keepIf(old, config, key, BOOLEANS::contains);
        }
        write(file, config);
    }

    /** Nothing of a link or of anything else than a plain file. */
    private Map<String, String> read(Path file) throws ProvisionException, InterruptedException {
        return Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) ? reader.read(file) : Map.of();
    }

    private static void keepProbed(Map<String, String> old, Map<String, String> config) {
        PROBED.forEach(key -> keepIf(old, config, key, BOOLEANS::contains));
    }

    /**
     * What {@code git submodule init} writes, which another slot may be using. Never {@code update}: it can be a command.
     */
    private static void keepSubmodules(Map<String, String> old, Map<String, String> config) {
        old.forEach((key, value) -> {
            if (key.startsWith("submodule.") && (key.endsWith(".url") || key.endsWith(".active"))) {
                config.put(key, value);
            }
        });
    }

    private static void keepIf(
            Map<String, String> old, Map<String, String> config, String key, Predicate<String> accepted) {
        String value = old.get(key);
        if (value != null && accepted.test(value)) {
            config.put(key, value);
        }
    }

    /** Writes a config file with one section per entry, which git reads as well as grouped ones. */
    private static void write(Path file, Map<String, String> config) throws IOException {
        StringBuilder text = new StringBuilder();
        config.forEach((key, value) -> {
            int first = key.indexOf('.');
            int last = key.lastIndexOf('.');
            text.append('[').append(key, 0, first);
            if (first != last) {
                text.append(" \"")
                        .append(key.substring(first + 1, last)
                                .replace("\\", "\\\\")
                                .replace("\"", "\\\""))
                        .append('"');
            }
            text.append("]\n\t")
                    .append(key.substring(last + 1))
                    .append(" = \"")
                    .append(value.replace("\\", "\\\\")
                            .replace("\"", "\\\"")
                            .replace("\n", "\\n")
                            .replace("\t", "\\t"))
                    .append("\"\n");
        });
        replace(file, text.toString());
    }

    /** Puts a new file in the place of whatever is there, atomically for a plain file that another git is reading. */
    private static void replace(Path file, String content) throws IOException {
        if (Files.isDirectory(file, LinkOption.NOFOLLOW_LINKS)) {
            delete(file);
        }
        Path tmp = Files.createTempFile(file.getParent(), "taskplan-", ".tmp");
        try {
            Files.writeString(tmp, content, StandardCharsets.UTF_8);
            Files.move(tmp, file, StandardCopyOption.ATOMIC_MOVE);
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    /** Deletes a tree without following links, including read-only directories (some build caches). */
    static void delete(Path path) throws IOException {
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
}
