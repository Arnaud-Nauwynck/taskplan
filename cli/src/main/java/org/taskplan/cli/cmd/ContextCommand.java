package org.taskplan.cli.cmd;

import static org.taskplan.cli.cmd.ResourceVerbs.canonicalId;
import static org.taskplan.cli.cmd.ResourceVerbs.resourcePath;

import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.Callable;
import org.taskplan.cli.TaskplanCommand;
import org.taskplan.cli.cmd.ResourceVerbs.Context;
import org.taskplan.cli.ids.ShortIds;
import picocli.CommandLine.Command;
import picocli.CommandLine.Model.CommandSpec;
import picocli.CommandLine.Option;
import picocli.CommandLine.ParameterException;
import picocli.CommandLine.Parameters;
import picocli.CommandLine.ParentCommand;
import picocli.CommandLine.Spec;

/**
 * {@code taskplan context [<id>] [--depth N|all] [--with-parents] [--status completed|all] [--max-chars N]} (PRD.md, Context
 * query): the outputs of the preceding tasks of a task.
 *
 * <p>It is one {@code GET} of {@code /plans/{plan}/task/{id}/context} with {@code depth}, {@code parents}, {@code status} and
 * {@code maxChars} query parameters. Each option is sent only when given, so the server defaults apply otherwise. The id is
 * optional: when it is omitted the environment variable {@code TASKPLAN_TASK} is used (the runner sets it), and when neither
 * is given the command is a usage error (exit code 2). Stdout is the context document as the server returned it.
 */
@Command(
        name = "context",
        description =
                "Outputs of the preceding tasks: GET /plans/{plan}/task/{id}/context (id defaults to TASKPLAN_TASK).")
public final class ContextCommand implements Callable<Integer> {

    /** Environment variable holding the task id when no id is given on the command line. */
    static final String TASK_ENV = "TASKPLAN_TASK";

    @ParentCommand
    TaskplanCommand root;

    @Spec
    CommandSpec spec;

    @Parameters(
            index = "0",
            arity = "0..1",
            paramLabel = "[<id>]",
            description = "Task id (short forms accepted). Defaults to $TASKPLAN_TASK.")
    String id;

    @Option(
            names = "--depth",
            paramLabel = "<N|all>",
            description = "How many predecessor levels to include (default all).")
    String depth;

    @Option(names = "--with-parents", description = "Also include the parent chain of the task.")
    boolean withParents;

    @Option(
            names = "--status",
            paramLabel = "<completed|all>",
            description = "Which predecessors to include (default completed).")
    String status;

    @Option(
            names = "--max-chars",
            paramLabel = "<N>",
            description = "Shorten the summaries to fit this many characters.")
    String maxChars;

    @Override
    public Integer call() {
        Context ctx = Context.of(root, spec);
        String taskId = resolveId(id, System.getenv());
        if (taskId == null) {
            throw new ParameterException(spec.commandLine(), "No task: pass <id> or set " + TASK_ENV);
        }
        String canonical;
        try {
            canonical = canonicalId(ShowCommand.TYPE, taskId, LocalDate.now());
        } catch (IllegalArgumentException e) {
            return ctx.emit(ShortIds.invalidProblem(e));
        }
        String path = resourcePath(ctx.plan(), ShowCommand.TYPE, canonical) + "/context"
                + ResourceVerbs.query(query(depth, withParents, status, maxChars));
        return ctx.emit(ctx.client().send("GET", path, null));
    }

    /** The id given on the command line, else {@code TASKPLAN_TASK} from {@code env}; null when neither is set. */
    static String resolveId(String argument, Map<String, String> env) {
        if (argument != null && !argument.isBlank()) {
            return argument.strip();
        }
        String fromEnv = env.get(TASK_ENV);
        return fromEnv == null || fromEnv.isBlank() ? null : fromEnv.strip();
    }

    /** The query parameters of the context call; options that are not given are left out. */
    static Map<String, String> query(String depth, boolean withParents, String status, String maxChars) {
        Map<String, String> query = new LinkedHashMap<>();
        if (depth != null) {
            query.put("depth", depth);
        }
        if (withParents) {
            query.put("parents", "true");
        }
        if (status != null) {
            query.put("status", status);
        }
        if (maxChars != null) {
            query.put("maxChars", maxChars);
        }
        return query;
    }
}
