package org.taskplan.client.codegen;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.taskplan.client.Json;

/**
 * Fails when the committed models differ from what {@code api/openapi.json} generates. {@code make codegen} rewrites them
 * (system property {@code taskplan.codegen.update}).
 */
class ModelsAreCurrentTest {

    /** Relative to the module directory, where Surefire runs. */
    private static final Path SNAPSHOT = Path.of("..", "api", "openapi.json");

    private static final Path SOURCES = Path.of("src", "main", "java", ModelGenerator.PACKAGE.replace('.', '/'));
    private static final Path REFLECT_CONFIG = Path.of(
            "src",
            "main",
            "resources",
            "META-INF",
            "native-image",
            "org.taskplan",
            "taskplan-client",
            "reflect-config.json");

    @Test
    void theCommittedModelsAreCurrent() throws IOException {
        ModelGenerator.Output output = ModelGenerator.generate(Json.mapper().readTree(Files.readString(SNAPSHOT)));
        if (Boolean.getBoolean("taskplan.codegen.update")) {
            write(output);
        }

        Map<String, String> committed = new TreeMap<>();
        for (Path file : files()) {
            committed.put(file.getFileName().toString(), Files.readString(file));
        }
        assertThat(committed)
                .as("the models are stale: run `make codegen` and commit the result")
                .isEqualTo(output.sources());
        assertThat(REFLECT_CONFIG).hasContent(output.reflectConfig());
    }

    private static List<Path> files() throws IOException {
        if (!Files.isDirectory(SOURCES)) {
            return List.of();
        }
        try (Stream<Path> files = Files.list(SOURCES)) {
            return files.toList();
        }
    }

    private static void write(ModelGenerator.Output output) throws IOException {
        Files.createDirectories(SOURCES);
        for (Path file : files()) {
            if (!output.sources().containsKey(file.getFileName().toString())) {
                Files.delete(file);
            }
        }
        for (Map.Entry<String, String> source : output.sources().entrySet()) {
            Files.writeString(SOURCES.resolve(source.getKey()), source.getValue());
        }
        Files.createDirectories(REFLECT_CONFIG.getParent());
        Files.writeString(REFLECT_CONFIG, output.reflectConfig());
    }
}
