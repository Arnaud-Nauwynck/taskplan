package org.taskplan.cli.cmd;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Properties;
import org.taskplan.cli.TaskplanCommand;
import org.taskplan.client.Json;
import picocli.CommandLine.Command;
import picocli.CommandLine.Model.CommandSpec;
import picocli.CommandLine.ParentCommand;
import picocli.CommandLine.Spec;

/** {@code taskplan version}: prints {@code {"version", "commit", "javaVersion"}} as JSON. No server call. */
@Command(name = "version", description = "Print the client version as JSON.")
public class VersionCommand implements Runnable {

    @ParentCommand
    TaskplanCommand root;

    @Spec
    CommandSpec spec;

    @Override
    public void run() {
        Properties build = buildProperties();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("version", build.getProperty("version", "unknown"));
        out.put("commit", stamped(build.getProperty("commit")));
        out.put("javaVersion", System.getProperty("java.version"));
        spec.commandLine().getOut().println(Json.write(out, root.options().pretty()));
    }

    private static String stamped(String value) {
        // Unresolved when built outside a git checkout.
        return value == null || value.isBlank() || value.startsWith("${") ? "unknown" : value;
    }

    private static Properties buildProperties() {
        Properties p = new Properties();
        try (InputStream in = VersionCommand.class.getResourceAsStream("/org/taskplan/cli/version.properties")) {
            if (in != null) {
                p.load(in);
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return p;
    }
}
