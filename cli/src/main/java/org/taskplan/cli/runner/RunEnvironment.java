package org.taskplan.cli.runner;

import java.util.LinkedHashMap;
import java.util.Map;
import org.taskplan.cli.runner.ShellExecutor.RunContext;
import org.taskplan.cli.trace.TraceContext;

/**
 * The environment rules of a run, shared by every executor: a command never sees the runner's own {@code TASKPLAN_*}
 * variables, only those of its run, and the token only when the run has one.
 */
final class RunEnvironment {

    private static final String PREFIX = "TASKPLAN_";

    private RunEnvironment() {}

    /** Removes every {@code TASKPLAN_*} variable. */
    static void scrub(Map<String, String> env) {
        env.keySet().removeIf(name -> name.startsWith(PREFIX));
    }

    /** The {@code TASKPLAN_*} variables of the run, in a fixed order. */
    static Map<String, String> variables(RunContext context) {
        Map<String, String> variables = new LinkedHashMap<>();
        variables.put("TASKPLAN_TASK", context.task());
        variables.put("TASKPLAN_PLAN", context.plan());
        variables.put("TASKPLAN_URL", context.url());
        variables.put("TASKPLAN_RUN", context.run());
        if (context.token() != null) {
            variables.put("TASKPLAN_TOKEN", context.token());
        }
        return variables;
    }

    /** Replaces every {@code TASKPLAN_*} variable of {@code env} by those of the run, and sets its trace context. */
    static void apply(Map<String, String> env, RunContext context) {
        scrub(env);
        env.putAll(variables(context));
        // The command runs in the taskrun's span: its own requests to the API join the trace of the run.
        env.remove(TraceContext.ENV);
        if (context.trace() != null) {
            env.put(TraceContext.ENV, context.trace().toHeader());
        }
    }
}
