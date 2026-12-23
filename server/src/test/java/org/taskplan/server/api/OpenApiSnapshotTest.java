package org.taskplan.server.api;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import tools.jackson.core.util.DefaultIndenter;
import tools.jackson.core.util.DefaultPrettyPrinter;

/**
 * Keeps {@code api/openapi.json}, the input of the client code generators, equal to the document the server serves for
 * the built-in types. {@code make codegen} rewrites it (system property {@code taskplan.openapi.update}).
 *
 * <p>The extra property gives this test a Spring context of its own: other tests register types in the shared ones.
 */
@SpringBootTest(webEnvironment = WebEnvironment.RANDOM_PORT, properties = "taskplan.test.openapi-snapshot=true")
class OpenApiSnapshotTest extends HttpApiTest {

    /** Relative to the module directory, where Surefire runs. */
    private static final Path SNAPSHOT = Path.of("..", "api", "openapi.json");

    @Test
    void theCommittedSnapshotIsCurrent() throws Exception {
        HttpResponse<String> response = send("GET", "/api/v1/openapi.json", null, null, null);
        assertThat(response.statusCode()).isEqualTo(200);
        // Fixed line ends, so the file does not depend on the platform that wrote it.
        DefaultIndenter indenter = new DefaultIndenter("  ", "\n");
        String current = JSON.writer()
                        .with(new DefaultPrettyPrinter()
                                .withObjectIndenter(indenter)
                                .withArrayIndenter(indenter))
                        .writeValueAsString(JSON.readTree(response.body()))
                + "\n";

        if (Boolean.getBoolean("taskplan.openapi.update")) {
            Files.createDirectories(SNAPSHOT.getParent());
            Files.writeString(SNAPSHOT, current);
        }

        assertThat(SNAPSHOT).as("run `make codegen`").exists();
        assertThat(Files.readString(SNAPSHOT))
                .as("api/openapi.json is stale: run `make codegen` and commit the result")
                .isEqualTo(current);
    }
}
