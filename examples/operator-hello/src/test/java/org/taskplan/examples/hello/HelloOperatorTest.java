package org.taskplan.examples.hello;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;
import java.time.Duration;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.SpringApplication;
import org.springframework.context.ConfigurableApplicationContext;
import org.taskplan.client.Json;
import org.taskplan.client.http.HttpApiClient;
import org.taskplan.client.model.Resource;
import org.taskplan.server.TaskplanServer;
import tools.jackson.databind.node.ObjectNode;

/** The example operator against a real server over HTTP, on a loopback port with a temporary data directory. */
class HelloOperatorTest {

    private static final String TOKEN = "tp_test-bootstrap-admin-token";

    @Test
    void labelsExistingAndNewGreetings(@TempDir Path dataDir) throws Exception {
        try (ConfigurableApplicationContext server = SpringApplication.run(
                        TaskplanServer.class,
                        "--server.address=127.0.0.1",
                        "--server.port=0",
                        "--taskplan.data-dir=" + dataDir,
                        "--taskplan.security.bootstrap-token=" + TOKEN);
                HttpApiClient api = client(server)) {
            String url = url(server);
            HelloOperator.ensureType(api);
            create(api, "before");

            AutoCloseable operator = HelloOperator.start(url, "root", TOKEN);
            try {
                await(() -> greeted(api, "before"));

                create(api, "after");
                await(() -> greeted(api, "after"));
            } finally {
                operator.close();
            }
        }
    }

    private static String url(ConfigurableApplicationContext server) {
        return "http://127.0.0.1:" + server.getEnvironment().getProperty("local.server.port");
    }

    private static HttpApiClient client(ConfigurableApplicationContext server) {
        return HttpApiClient.builder(url(server)).token(TOKEN).build();
    }

    private static void create(HttpApiClient api, String id) {
        ObjectNode greeting = Json.mapper().createObjectNode();
        greeting.put("id", id);
        greeting.put("message", "hello");
        api.create("root", HelloOperator.TYPE, greeting);
    }

    private static boolean greeted(HttpApiClient api, String id) {
        Resource greeting = api.get("root", HelloOperator.TYPE, id);
        return greeting.labels() != null && "true".equals(greeting.labels().get(HelloOperator.LABEL));
    }

    private static void await(BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + Duration.ofSeconds(20).toNanos();
        while (!condition.getAsBoolean() && System.nanoTime() < deadline) {
            Thread.sleep(50);
        }
        assertThat(condition.getAsBoolean()).isTrue();
    }
}
