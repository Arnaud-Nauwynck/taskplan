package org.taskplan.server;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.stream.Stream;
import org.springframework.test.context.DynamicPropertyRegistry;

/**
 * Keeps Spring tests off {@code .taskplan-data}. Every Spring test context gets its own fresh data directory under the
 * system temp dir, so no run sees state left by an earlier one. Each cached context opens its own file store, and the file
 * store refuses a second open of one directory, hence one directory per context.
 */
public final class TestDataDir {

    private static final List<Path> CREATED = new CopyOnWriteArrayList<>();

    static {
        Runtime.getRuntime().addShutdownHook(new Thread(() -> CREATED.forEach(TestDataDir::deleteTree)));
    }

    private TestDataDir() {}

    /** Sets {@code taskplan.data-dir} for a {@code @DynamicPropertySource} method; the supplier runs once per context. */
    public static void register(DynamicPropertyRegistry registry) {
        registry.add("taskplan.data-dir", () -> fresh().toString());
    }

    private static Path fresh() {
        try {
            Path dir = Files.createTempDirectory("taskplan-test-data-");
            CREATED.add(dir);
            return dir;
        } catch (IOException e) {
            throw new UncheckedIOException("cannot create a test data directory", e);
        }
    }

    private static void deleteTree(Path dir) {
        try (Stream<Path> paths = Files.walk(dir)) {
            paths.sorted(Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
        } catch (IOException ignored) {
            // Best effort: the directory is under the system temp dir.
        }
    }
}
