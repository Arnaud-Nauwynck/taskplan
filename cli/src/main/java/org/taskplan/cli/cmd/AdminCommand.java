package org.taskplan.cli.cmd;

import java.io.IOException;
import java.io.PrintWriter;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.Callable;
import org.taskplan.cli.TaskplanCommand;
import org.taskplan.cli.client.ApiClient;
import org.taskplan.cli.client.ApiResult;
import org.taskplan.cli.client.ExitCodes;
import org.taskplan.cli.client.ResultPrinter;
import org.taskplan.client.Json;
import picocli.CommandLine.Command;
import picocli.CommandLine.Model.CommandSpec;
import picocli.CommandLine.Option;
import picocli.CommandLine.ParentCommand;
import picocli.CommandLine.Spec;

/**
 * {@code taskplan admin}: operator commands. {@code taskplan admin backup --out <dir>} is the only one for now.
 */
@Command(
        name = "admin",
        description = "Operator commands (backup).",
        mixinStandardHelpOptions = false,
        subcommands = {AdminCommand.Backup.class})
public class AdminCommand implements Runnable {

    @ParentCommand
    TaskplanCommand root;

    @Spec
    CommandSpec spec;

    @Override
    public void run() {
        spec.commandLine().usage(spec.commandLine().getErr());
    }

    /**
     * {@code taskplan admin backup --out <dir> [--data-dir <dir>]}: forces a snapshot through {@code POST /admin/snapshot},
     * then copies the data directory into {@code <dir>} (see {@link DataDirBackup}). The copy restores at least the snapshot's
     * revision: start a server on the copied directory to restore it. Needs the admin role and read access to the data
     * directory, so it runs on the host that holds the server's files. Stdout carries {@code {"revision", "out", "files"}}.
     */
    @Command(name = "backup", description = "Snapshot the server and copy its data directory to a new directory.")
    public static final class Backup implements Callable<Integer> {

        @ParentCommand
        AdminCommand admin;

        @Spec
        CommandSpec spec;

        @Option(names = "--out", required = true, paramLabel = "<dir>", description = "New or empty target directory.")
        Path out;

        @Option(
                names = "--data-dir",
                paramLabel = "<dir>",
                description = "The server's data directory (default: the local server's data directory).")
        Path dataDir;

        @Override
        public Integer call() {
            TaskplanCommand root = admin.root;
            ApiClient client = ApiClient.create(root.config(), System.getenv());
            ApiResult snapshot = client.send("POST", "/admin/snapshot", null);
            if (snapshot.status() < 200 || snapshot.status() >= 300) {
                return print(snapshot, root);
            }
            long revision =
                    Json.mapper().readTree(snapshot.body()).path("revision").asLong();
            Path source = dataDir == null
                    ? LocalServer.defaultDataDir(System.getenv(), System.getProperty("user.home"))
                    : dataDir.toAbsolutePath();
            int files;
            try {
                files = DataDirBackup.copy(source, out.toAbsolutePath(), revision);
            } catch (IOException e) {
                spec.commandLine().getErr().println("backup failed: " + e.getMessage());
                return ExitCodes.INVALID_INPUT;
            }
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("revision", revision);
            body.put("out", out.toAbsolutePath().toString());
            body.put("files", files);
            PrintWriter stdout = spec.commandLine().getOut();
            stdout.println(Json.write(body, root.options().pretty()));
            stdout.flush();
            return ExitCodes.OK;
        }

        private int print(ApiResult result, TaskplanCommand root) {
            try {
                return ResultPrinter.print(
                        result,
                        root.options().pretty(),
                        false,
                        spec.commandLine().getOut());
            } catch (IOException e) {
                throw new IllegalStateException(e);
            }
        }
    }
}
