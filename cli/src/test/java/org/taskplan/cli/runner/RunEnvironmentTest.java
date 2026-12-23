package org.taskplan.cli.runner;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.taskplan.cli.runner.ShellExecutor.RunContext;
import org.taskplan.cli.trace.TraceContext;

class RunEnvironmentTest {

    private static final String PARENT = "00-" + "1".repeat(32) + "-" + "2".repeat(16) + "-01";

    @Test
    void dropsTheRunnersOwnTaskplanVariables() {
        Map<String, String> env = new HashMap<>(Map.of("TASKPLAN_TOKEN", "runner", "TASKPLAN_AGENT", "a", "PATH", "p"));

        RunEnvironment.apply(env, new RunContext("t", "p", "u", null, "r"));

        assertThat(env).containsOnlyKeys("PATH", "TASKPLAN_TASK", "TASKPLAN_PLAN", "TASKPLAN_URL", "TASKPLAN_RUN");
    }

    @Test
    void exportsTheTokenOfTheRunOnlyWhenItHasOne() {
        assertThat(RunEnvironment.variables(new RunContext("t", "p", "u", "tok", "r")))
                .containsEntry("TASKPLAN_TOKEN", "tok")
                .containsOnlyKeys("TASKPLAN_TASK", "TASKPLAN_PLAN", "TASKPLAN_URL", "TASKPLAN_RUN", "TASKPLAN_TOKEN");
        assertThat(RunEnvironment.variables(new RunContext("t", "p", "u", null, "r")))
                .doesNotContainKey("TASKPLAN_TOKEN");
        assertThat(new RunContext("t", "p", "u", "secret-tok", "r").toString()).doesNotContain("secret-tok");
    }

    @Test
    void passesTheTaskrunTraceAsTraceparent() {
        Map<String, String> env = new HashMap<>(Map.of("TRACEPARENT", PARENT));
        String run = "00-" + "a".repeat(32) + "-" + "b".repeat(16) + "-01";

        RunEnvironment.apply(env, new RunContext("t", "p", "u", null, "r", TraceContext.parse(run)));

        // The runner's own parent context is replaced by the taskrun's: the command joins the run's trace.
        assertThat(env).containsEntry("TRACEPARENT", run);
    }

    @Test
    void untracedRunDoesNotInheritTheRunnersTraceparent() {
        Map<String, String> env = new HashMap<>(Map.of("TRACEPARENT", PARENT));

        RunEnvironment.apply(env, new RunContext("t", "p", "u", null, "r"));

        assertThat(env).doesNotContainKey("TRACEPARENT");
    }
}
