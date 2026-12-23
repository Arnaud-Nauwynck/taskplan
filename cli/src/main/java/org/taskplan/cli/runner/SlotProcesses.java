package org.taskplan.cli.runner;

import java.io.IOException;
import java.nio.charset.Charset;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.stream.Stream;

/**
 * Finds the processes started in a slot, also after the runner that started them is gone. {@link ShellExecutor} sets
 * {@link #ENV} to the directory a command starts in, and its descendants inherit it, also those that moved to another
 * process group or session. A process that was given a clean environment ({@code env -i}, {@code sudo}) is not found.
 *
 * <p>Reads {@code /proc}, so it finds nothing on a system without it; only the processes of the runner's own user can be
 * read.
 */
final class SlotProcesses {

    /** The variable naming the directory a command was started in. */
    static final String ENV = "TASKPLAN_SLOT";

    private static final Duration POLL = Duration.ofMillis(50);

    /** How long a process may take to go after {@code SIGKILL}. */
    private static final Duration KILL_WAIT = Duration.ofSeconds(5);

    private SlotProcesses() {}

    /** The value of {@link #ENV} for a command started in {@code dir}. */
    static String mark(Path dir) {
        try {
            return dir.toRealPath().toString();
        } catch (IOException e) {
            return dir.toAbsolutePath().normalize().toString();
        }
    }

    /**
     * Ends every process that was started in {@code dir} or below: {@code SIGTERM}, so that git removes its lock files,
     * then {@code SIGKILL} after the grace period. This process and its ancestors are left alone.
     *
     * @return how many processes were found at first
     * @throws IllegalStateException when some are still there after {@code SIGKILL}
     */
    static int kill(Path dir, Duration grace) throws InterruptedException {
        String slot = mark(dir);
        long start = System.nanoTime();
        List<ProcessHandle> found = find(slot);
        int count = found.size();
        found.forEach(ProcessHandle::destroy);
        while (!found.isEmpty()) {
            Thread.sleep(POLL);
            // Looked up again: a process may have started another one meanwhile.
            found = find(slot);
            long elapsed = System.nanoTime() - start;
            if (!found.isEmpty() && elapsed > grace.plus(KILL_WAIT).toNanos()) {
                throw new IllegalStateException("cannot kill the processes left in " + dir + ": "
                        + found.stream().map(ProcessHandle::pid).toList());
            }
            if (elapsed > grace.toNanos()) {
                found.forEach(ProcessHandle::destroyForcibly);
            }
        }
        return count;
    }

    private static List<ProcessHandle> find(String slot) {
        Charset charset = Charset.forName(System.getProperty("sun.jnu.encoding", "UTF-8"));
        List<Long> own = Stream.iterate(
                        ProcessHandle.current(),
                        process -> process != null,
                        process -> process.parent().orElse(null))
                .map(ProcessHandle::pid)
                .toList();
        return ProcessHandle.allProcesses()
                .filter(process -> !own.contains(process.pid()) && startedIn(process.pid(), slot, charset))
                .toList();
    }

    private static boolean startedIn(long pid, String slot, Charset charset) {
        byte[] environment;
        try {
            environment = Files.readAllBytes(Path.of("/proc", Long.toString(pid), "environ"));
        } catch (IOException e) {
            // Gone, or another user's. A zombie reads as empty.
            return false;
        }
        for (String variable : new String(environment, charset).split("\0")) {
            if (variable.startsWith(ENV + "=")) {
                String value = variable.substring(ENV.length() + 1);
                return value.equals(slot) || value.startsWith(slot + "/");
            }
        }
        return false;
    }
}
