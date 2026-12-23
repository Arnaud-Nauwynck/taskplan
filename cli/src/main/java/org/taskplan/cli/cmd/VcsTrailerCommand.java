package org.taskplan.cli.cmd;

import static org.taskplan.cli.cmd.ResourceVerbs.canonicalId;
import static org.taskplan.cli.cmd.ResourceVerbs.invalidInput;

import java.io.IOException;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.concurrent.Callable;
import org.taskplan.cli.client.ApiResult;
import org.taskplan.cli.client.ExitCodes;
import org.taskplan.cli.client.ResultPrinter;
import org.taskplan.cli.ids.ShortIds;
import org.taskplan.cli.vcs.VcsTrailers;
import org.taskplan.client.Json;
import picocli.CommandLine.Command;
import picocli.CommandLine.Model.CommandSpec;
import picocli.CommandLine.Option;
import picocli.CommandLine.Parameters;
import picocli.CommandLine.ParentCommand;
import picocli.CommandLine.Spec;
import tools.jackson.databind.node.ObjectNode;

/**
 * {@code taskplan vcs trailer <commit-msg-file> [--task <id>]}: adds {@code Taskplan: <id>} to a commit message file, the
 * task being {@code --task} or {@code $TASKPLAN_TASK}. Meant for a {@code commit-msg} hook, which git calls with the message
 * file as its argument. An existing trailer for the same task is left alone, so the hook is idempotent.
 *
 * <p>Stdout carries {@code {"file": ..., "trailer": "Taskplan: <id>", "changed": <bool>}}.
 */
@Command(
        name = "trailer",
        description = "Add the Taskplan: <task-id> trailer to a commit message file (commit-msg hook).")
public final class VcsTrailerCommand implements Callable<Integer> {

    /** Environment variable that names the task of the commit. */
    static final String TASK_ENV = "TASKPLAN_TASK";

    @ParentCommand
    VcsCommand group;

    @Spec
    CommandSpec spec;

    @Parameters(index = "0", paramLabel = "<commit-msg-file>", description = "The commit message file to update.")
    String file;

    @Option(names = "--task", paramLabel = "<id>", description = "Task id (default: $" + TASK_ENV + ").")
    String task;

    @Override
    public Integer call() {
        String taskId = task != null ? task : System.getenv(TASK_ENV);
        if (taskId == null || taskId.isBlank()) {
            return fail(invalidInput("no task: pass --task <id> or set " + TASK_ENV));
        }
        String canonical;
        try {
            canonical = canonicalId("task", taskId.strip(), LocalDate.now());
        } catch (IllegalArgumentException e) {
            return fail(ShortIds.invalidProblem(e));
        }
        Path path = Path.of(file);
        String original;
        try {
            original = Files.readString(path, StandardCharsets.UTF_8);
        } catch (IOException e) {
            return fail(invalidInput("cannot read commit message file: " + e.getMessage()));
        }
        String updated = VcsTrailers.withTrailer(original, VcsTrailers.TASKPLAN, canonical);
        boolean changed = !updated.equals(original);
        try {
            if (changed) {
                Files.writeString(path, updated, StandardCharsets.UTF_8);
            }
        } catch (IOException e) {
            return fail(invalidInput("cannot write commit message file: " + e.getMessage()));
        }
        ObjectNode out = Json.mapper().createObjectNode();
        out.put("file", file);
        out.put("trailer", VcsTrailers.TASKPLAN + ": " + canonical);
        out.put("changed", changed);
        PrintWriter stdout = spec.commandLine().getOut();
        stdout.println(Json.write(out, false));
        stdout.flush();
        return ExitCodes.OK;
    }

    private Integer fail(ApiResult result) {
        try {
            int code =
                    ResultPrinter.print(result, false, false, spec.commandLine().getErr());
            spec.commandLine().getErr().println();
            return code;
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }
}
