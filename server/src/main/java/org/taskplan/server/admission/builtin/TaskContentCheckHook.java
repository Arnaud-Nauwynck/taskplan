package org.taskplan.server.admission.builtin;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Optional;
import java.util.regex.Pattern;
import org.taskplan.server.admission.AdmissionHook;
import org.taskplan.server.admission.AdmissionRequest;
import org.taskplan.server.admission.AdmissionResponse;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * Built-in hook {@code task-content-check} (PRD.md, Privileged task fields, Validation on write): refuses shell control
 * syntax in {@code contextCommands} (each is one argv line), enforces the byte limits of {@code preprompt} and
 * {@code contextCommands}, and refuses known credential formats and PEM blocks in task and comment texts. The secret scan
 * is a guard against accidents, not a security control. Only values a write changes are checked, so a resource stored
 * before a rule existed can still be edited. Validating: it never changes the object; rejections are 422.
 */
public final class TaskContentCheckHook implements AdmissionHook {

    /** Name the resource naming this hook uses ({@code builtin: task-content-check}). */
    public static final String NAME = "task-content-check";

    static final String TASK_TYPE = "task";
    static final String COMMENT_TYPE = "comment";

    private static final int MAX_PREPROMPT_BYTES = 16 * 1024;
    private static final int MAX_COMMAND_BYTES = 512;
    private static final String SHELL_SYNTAX = "|;&<>`";

    private static final List<String> TASK_TEXTS =
            List.of("title", "spec", "preprompt", "contextCommands", "shellCommand", "outputSummary");
    private static final List<String> COMMENT_TEXTS = List.of("body");

    /** Token prefixes followed by enough characters to be a key, so that naming a prefix in a text is not refused. */
    private static final Pattern SECRET = Pattern.compile("(?<![A-Za-z0-9_])(?:"
            + "tp_[A-Za-z0-9]{43}" // taskplan API key
            + "|(?:AKIA|ASIA)[0-9A-Z]{16}" // AWS access key id
            + "|gh[pousr]_[A-Za-z0-9]{36}" // GitHub token
            + "|github_pat_[A-Za-z0-9_]{60}" // GitHub fine-grained token
            + "|glpat-[A-Za-z0-9_-]{20}" // GitLab token
            + "|AIza[0-9A-Za-z_-]{35}" // Google API key
            + "|xox[abprs]-[0-9]{6}[A-Za-z0-9-]{4}" // Slack token
            + ")|-----BEGIN [A-Z0-9 ]{1,60}-----");

    @Override
    public String name() {
        return NAME;
    }

    @Override
    public Phase phase() {
        return Phase.VALIDATING;
    }

    @Override
    public AdmissionResponse review(AdmissionRequest request) {
        List<String> fields = TASK_TYPE.equals(request.type())
                ? TASK_TEXTS
                : COMMENT_TYPE.equals(request.type()) ? COMMENT_TEXTS : List.of();
        ObjectNode object = request.object();
        if (object == null) {
            return AdmissionResponse.allow();
        }
        for (String field : fields) {
            JsonNode value = object.get(field);
            JsonNode old =
                    request.oldObject() == null ? null : request.oldObject().get(field);
            if (value == null || value.equals(old)) {
                continue;
            }
            Optional<String> problem = problemOf(field, value);
            if (problem.isPresent()) {
                return AdmissionResponse.deny(422, problem.get());
            }
        }
        return AdmissionResponse.allow();
    }

    private static Optional<String> problemOf(String field, JsonNode value) {
        if (value.isArray()) {
            for (JsonNode item : value) {
                Optional<String> problem = problemOf(field, item);
                if (problem.isPresent()) {
                    return problem;
                }
            }
            return Optional.empty();
        }
        if (!value.isString()) {
            return Optional.empty(); // the schema check names a wrong type
        }
        String text = value.stringValue();
        if (SECRET.matcher(text).find()) {
            // the message never repeats the text: it would copy the secret into logs
            return Optional.of(field + " looks like it holds a credential or a PEM block; task and comment texts must "
                    + "not contain secrets");
        }
        int bytes = text.getBytes(StandardCharsets.UTF_8).length;
        if ("preprompt".equals(field) && bytes > MAX_PREPROMPT_BYTES) {
            return Optional.of("preprompt is longer than " + MAX_PREPROMPT_BYTES + " bytes");
        }
        if ("contextCommands".equals(field)) {
            if (bytes > MAX_COMMAND_BYTES) {
                return Optional.of("a context command is longer than " + MAX_COMMAND_BYTES + " bytes");
            }
            return shellSyntax(text)
                    .map(found -> "contextCommands run without a shell; shell syntax is not allowed: " + found);
        }
        return Optional.empty();
    }

    /**
     * The first shell control syntax of a command line outside quotes, as the runner's parser reads it: quotes group, a
     * backslash escapes outside single quotes, and a line break is refused anywhere.
     */
    private static Optional<String> shellSyntax(String line) {
        char quote = 0;
        for (int i = 0; i < line.length(); i++) {
            char c = line.charAt(i);
            if (c == '\n' || c == '\r' || c == '\0') {
                return Optional.of("a line break");
            }
            if (quote != 0 && c == quote) {
                quote = 0;
            } else if (c == '\\' && quote != '\'') {
                i++;
            } else if (quote == 0) {
                if (c == '\'' || c == '"') {
                    quote = c;
                } else if (SHELL_SYNTAX.indexOf(c) >= 0) {
                    return Optional.of(String.valueOf(c));
                } else if (line.startsWith("$(", i)) {
                    return Optional.of("$(");
                }
            }
        }
        return Optional.empty();
    }
}
