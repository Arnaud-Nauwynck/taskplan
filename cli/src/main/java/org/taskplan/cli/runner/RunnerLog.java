package org.taskplan.cli.runner;

import java.io.PrintStream;
import java.time.Clock;
import java.util.LinkedHashMap;
import java.util.Map;
import org.taskplan.client.Json;
import tools.jackson.databind.node.ObjectNode;

/**
 * Structured runner log: one JSON object per line, written to stderr (stdout is reserved for JSON results, see PRD.md, CLI
 * output contract).
 *
 * <p>Each line carries {@code time}, {@code level}, {@code event} and the given fields.
 */
public final class RunnerLog {

    private final PrintStream out;
    private final Clock clock;

    public RunnerLog(PrintStream out, Clock clock) {
        this.out = out;
        this.clock = clock;
    }

    /** Logs an informational event; {@code keyValues} alternates field names and values. */
    public void info(String event, Object... keyValues) {
        write("info", event, keyValues);
    }

    /** Logs a warning; {@code keyValues} alternates field names and values. */
    public void warn(String event, Object... keyValues) {
        write("warn", event, keyValues);
    }

    /** Logs an error; {@code keyValues} alternates field names and values. */
    public void error(String event, Object... keyValues) {
        write("error", event, keyValues);
    }

    private synchronized void write(String level, String event, Object... keyValues) {
        if (keyValues.length % 2 != 0) {
            throw new IllegalArgumentException("keyValues must come in pairs");
        }
        Map<String, Object> fields = new LinkedHashMap<>();
        for (int i = 0; i < keyValues.length; i += 2) {
            fields.put(String.valueOf(keyValues[i]), keyValues[i + 1]);
        }
        ObjectNode line = Json.mapper().createObjectNode();
        line.put("time", clock.instant().toString());
        line.put("level", level);
        line.put("event", event);
        fields.forEach(line::putPOJO);
        out.println(Json.write(line, false));
    }
}
