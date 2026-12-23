package org.taskplan.cli.vcs;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * The commit and pull request trailers of the VCS linkage (PRD.md, VCS linkage): {@code Taskplan: <task-id>} names the task a
 * commit belongs to, {@code Closes: <task-id>} asks for the task to be closed when the change is merged.
 *
 * <p>Trailers are read line by line ({@code Key: value}, key case-insensitive), so they work both in a commit message and in
 * a pull request body. {@link #withTrailer} appends a trailer to a commit message the way {@code git interpret-trailers}
 * does: into the last paragraph when that paragraph is already a trailer block, else as a new paragraph.
 */
public final class VcsTrailers {

    /** Trailer naming the task a commit belongs to. */
    public static final String TASKPLAN = "Taskplan";

    /** Trailer asking for the task to be closed when the change is merged. */
    public static final String CLOSES = "Closes";

    /** A line that looks like a trailer: a token, a colon, then a value. */
    private static final Pattern TRAILER_LINE = Pattern.compile("^[A-Za-z0-9-]+: .*$");

    private VcsTrailers() {}

    /** The non-empty values of the trailers {@code key} found in {@code text}, in order of appearance, without duplicates. */
    static List<String> values(String text, String key) {
        List<String> values = new ArrayList<>();
        if (text == null) {
            return values;
        }
        for (String line : text.split("\\R")) {
            int colon = line.indexOf(':');
            if (colon > 0 && line.substring(0, colon).strip().equalsIgnoreCase(key)) {
                String value = line.substring(colon + 1).strip();
                if (!value.isEmpty() && !values.contains(value)) {
                    values.add(value);
                }
            }
        }
        return values;
    }

    /**
     * {@code message} with the trailer {@code key: value} added, unless the same trailer is already there. A non-empty result
     * ends with a newline.
     */
    public static String withTrailer(String message, String key, String value) {
        String trimmed = message == null ? "" : message.stripTrailing();
        String line = key + ": " + value;
        if (values(trimmed, key).contains(value)) {
            return trimmed.isEmpty() ? "" : trimmed + "\n";
        }
        if (trimmed.isEmpty()) {
            return line + "\n";
        }
        int paragraphStart = trimmed.lastIndexOf("\n\n");
        if (paragraphStart >= 0) {
            String last = trimmed.substring(paragraphStart + 2);
            boolean trailerBlock =
                    last.lines().allMatch(l -> TRAILER_LINE.matcher(l).matches());
            if (trailerBlock) {
                return trimmed + "\n" + line + "\n";
            }
        }
        return trimmed + "\n\n" + line + "\n";
    }
}
