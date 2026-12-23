package org.taskplan.cli.cmd;

import static org.taskplan.cli.cmd.ResourceVerbs.canonicalId;
import static org.taskplan.cli.cmd.ResourceVerbs.resourcePath;

import java.time.LocalDate;
import java.util.Map;
import java.util.concurrent.Callable;
import org.taskplan.cli.TaskplanCommand;
import org.taskplan.cli.cmd.ResourceVerbs.Context;
import org.taskplan.cli.ids.ShortIds;
import picocli.CommandLine.Command;
import picocli.CommandLine.Model.CommandSpec;
import picocli.CommandLine.Option;
import picocli.CommandLine.Parameters;
import picocli.CommandLine.ParentCommand;
import picocli.CommandLine.Spec;

/**
 * {@code taskplan show <id> [--with comments,context,deps,lease]}: one task, optionally with its comments, appended context,
 * dependencies and claim.
 *
 * <p>Without {@code --with} this is a plain {@code GET} of the task. With it, one {@code GET} of the task with
 * {@code ?include=} returns the aggregate document ({@code {"task": ..., "comments": [...], ...}}, see the server's
 * {@code TaskShow}); the command makes exactly one HTTP call either way.
 */
@Command(name = "show", description = "Show one task: GET /plans/{plan}/task/{id}, optionally with ?include=.")
public class ShowCommand implements Callable<Integer> {

    static final String TYPE = "task";

    @ParentCommand
    TaskplanCommand root;

    @Spec
    CommandSpec spec;

    @Parameters(index = "0", paramLabel = "<id>", description = "Task id (day id or its short form).")
    String id;

    @Option(
            names = "--with",
            split = ",",
            paramLabel = "<name>",
            description = "Also return: comments, context, deps (blockers and dependants), lease.")
    String[] with;

    @Override
    public Integer call() {
        Context ctx = Context.of(root, spec);
        String canonical;
        try {
            canonical = canonicalId(TYPE, id, LocalDate.now());
        } catch (IllegalArgumentException e) {
            return ctx.emit(ShortIds.invalidProblem(e));
        }
        String path = resourcePath(ctx.plan(), TYPE, canonical);
        String include = with == null ? null : String.join(",", with);
        if (include != null && include.isBlank()) {
            return ctx.emit(ResourceVerbs.invalidInput("--with needs at least one of comments, context, deps, lease"));
        }
        Map<String, String> query = include == null ? Map.of() : Map.of("include", include);
        return ctx.emit(ctx.client().send("GET", path + ResourceVerbs.query(query), null));
    }
}
