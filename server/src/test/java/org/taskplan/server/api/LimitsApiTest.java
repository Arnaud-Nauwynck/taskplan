package org.taskplan.server.api;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.net.http.HttpResponse;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;

/** The resource limits of PRD.md, Limits: labels, resource body size and request body size. */
@SpringBootTest(webEnvironment = WebEnvironment.RANDOM_PORT)
class LimitsApiTest extends HttpApiTest {

    private static final String TASKS = "/api/v1/plans/root/task";

    private HttpResponse<String> create(String fields) throws IOException, InterruptedException {
        return send("POST", TASKS, JSON_TYPE, null, "{\"title\":\"t\"," + fields + "}");
    }

    private static String labels(int count) {
        return IntStream.range(0, count)
                .mapToObj(i -> "\"l" + i + "\":\"v\"")
                .collect(Collectors.joining(",", "{", "}"));
    }

    @Test
    void fiftyLabelsAreAcceptedAndOneMoreIsASchemaViolation() throws IOException, InterruptedException {
        assertThat(create("\"spec\":\"s\",\"labels\":" + labels(50)).statusCode())
                .isEqualTo(201);

        HttpResponse<String> over = create("\"spec\":\"s\",\"labels\":" + labels(51));

        assertThat(over.statusCode()).isEqualTo(422);
        assertThat(problemCode(over)).isEqualTo("schema_violation");
    }

    @Test
    void anOversizedBodyIs413() throws IOException, InterruptedException {
        for (int size : new int[] {(1 << 20) + 1, (2 << 20) + 1}) {
            HttpResponse<String> response = create("\"spec\":\"" + "x".repeat(size) + "\"");

            assertThat(response.statusCode()).isEqualTo(413);
            assertThat(problemCode(response)).isEqualTo("payload_too_large");
        }
    }
}
