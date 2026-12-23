package org.taskplan.cli.config;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Reads the client config file, {@code $XDG_CONFIG_HOME/taskplan/config.yaml} (PRD.md, Client rules). Only flat {@code key:
 * value} lines are understood: the keys {@code url}, {@code token}, {@code agent} and {@code plan}. Comments, blank lines,
 * quoted values and indented lines (nested blocks such as profiles, not supported yet) are handled; unknown keys are kept
 * and ignored by the resolver.
 */
public final class ConfigFile {

    private ConfigFile() {}

    /** The config file location: {@code $XDG_CONFIG_HOME/taskplan/config.yaml}, else {@code ~/.config/...}. */
    public static Path defaultPath(Map<String, String> env, String userHome) {
        String xdg = env.get("XDG_CONFIG_HOME");
        Path base = xdg == null || xdg.isBlank() ? Path.of(userHome, ".config") : Path.of(xdg);
        return base.resolve("taskplan").resolve("config.yaml");
    }

    /** The values in the file, or an empty map when the file does not exist. */
    public static Map<String, String> read(Path file) {
        if (!Files.isRegularFile(file)) {
            return Map.of();
        }
        try {
            return parse(Files.readAllLines(file, StandardCharsets.UTF_8));
        } catch (IOException e) {
            throw new UncheckedIOException("cannot read " + file, e);
        }
    }

    /**
     * Parses the flat {@code key: value} lines.
     *
     * @throws IllegalArgumentException on a top-level line without a colon, naming its line number
     */
    public static Map<String, String> parse(List<String> lines) {
        Map<String, String> values = new LinkedHashMap<>();
        for (int i = 0; i < lines.size(); i++) {
            String line = lines.get(i).stripTrailing();
            String trimmed = line.strip();
            if (trimmed.isEmpty() || trimmed.startsWith("#") || Character.isWhitespace(line.charAt(0))) {
                continue;
            }
            int colon = line.indexOf(':');
            if (colon <= 0) {
                throw new IllegalArgumentException("config file line " + (i + 1) + ": expected 'key: value'");
            }
            String key = line.substring(0, colon).strip();
            String value = unquote(line.substring(colon + 1).strip());
            if (!value.isEmpty()) {
                values.put(key, value);
            }
        }
        return values;
    }

    /**
     * Sets the given top-level keys in the file, creating it when missing. Other lines (comments, unknown keys, blank lines)
     * are kept as they are; an existing line for a given key is replaced in place, a missing key is appended. The file is
     * replaced atomically and, where the file system supports it, made readable by its owner only, since it may hold a token.
     *
     * @throws IllegalArgumentException when a value contains a double quote or a line break
     * @throws UncheckedIOException when the file cannot be written
     */
    public static void update(Path file, Map<String, String> values) {
        for (String value : values.values()) {
            if (value.contains("\"") || value.contains("\n") || value.contains("\r")) {
                throw new IllegalArgumentException("config values cannot contain quotes or line breaks");
            }
        }
        try {
            List<String> lines =
                    Files.isRegularFile(file) ? Files.readAllLines(file, StandardCharsets.UTF_8) : List.of();
            Set<String> pending = new LinkedHashSet<>(values.keySet());
            List<String> out = new ArrayList<>();
            for (String line : lines) {
                String key = topLevelKey(line);
                if (key != null && values.containsKey(key)) {
                    // The first line for the key takes the new value; later duplicates are dropped.
                    if (pending.remove(key)) {
                        out.add(assignment(key, values.get(key)));
                    }
                } else {
                    out.add(line);
                }
            }
            for (String key : pending) {
                out.add(assignment(key, values.get(key)));
            }
            writeAtomically(file, String.join("\n", out) + "\n");
        } catch (IOException e) {
            throw new UncheckedIOException("cannot write " + file, e);
        }
    }

    /** The key of a top-level {@code key: value} line, or null for comments, blank and indented lines. */
    private static String topLevelKey(String line) {
        String stripped = line.strip();
        if (stripped.isEmpty() || stripped.startsWith("#") || Character.isWhitespace(line.charAt(0))) {
            return null;
        }
        int colon = line.indexOf(':');
        return colon <= 0 ? null : line.substring(0, colon).strip();
    }

    private static String assignment(String key, String value) {
        return key + ": \"" + value + "\"";
    }

    private static void writeAtomically(Path file, String content) throws IOException {
        Path absolute = file.toAbsolutePath();
        Path parent = absolute.getParent();
        Files.createDirectories(parent);
        Path temp = Files.createTempFile(parent, ".config", ".tmp");
        try {
            restrictToOwner(temp);
            Files.writeString(temp, content, StandardCharsets.UTF_8);
            Files.move(temp, absolute, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } finally {
            Files.deleteIfExists(temp);
        }
    }

    private static void restrictToOwner(Path file) throws IOException {
        try {
            Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-------"));
        } catch (UnsupportedOperationException e) {
            // Not a POSIX file system: nothing to restrict.
        }
    }

    /** Strips one pair of matching quotes, or a trailing {@code # comment} from an unquoted value. */
    private static String unquote(String value) {
        if (value.length() >= 2
                && (value.charAt(0) == '"' || value.charAt(0) == '\'')
                && value.charAt(value.length() - 1) == value.charAt(0)) {
            return value.substring(1, value.length() - 1);
        }
        int comment = value.indexOf(" #");
        return comment < 0 ? value : value.substring(0, comment).strip();
    }
}
