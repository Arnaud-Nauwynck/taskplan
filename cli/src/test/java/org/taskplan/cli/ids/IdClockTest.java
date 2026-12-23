package org.taskplan.cli.ids;

import static org.assertj.core.api.Assertions.assertThat;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.taskplan.cli.client.ApiClient;
import org.taskplan.cli.config.ClientConfig;

class IdClockTest {

    private HttpServer server;
    private final AtomicInteger infoCalls = new AtomicInteger();
    private final AtomicReference<String> infoBody = new AtomicReference<>();
    private volatile int infoStatus = 200;

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/v1/info", exchange -> {
            infoCalls.incrementAndGet();
            byte[] bytes = infoBody.get().getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(infoStatus, bytes.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(bytes);
            }
        });
        server.start();
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    private IdClock clock() {
        ClientConfig config =
                new ClientConfig("http://127.0.0.1:" + server.getAddress().getPort(), null, null, null, null);
        return new IdClock(ApiClient.create(config, Map.of()));
    }

    @Test
    void usesServerTodayAndCachesIt() {
        infoBody.set("{\"timezone\":\"UTC\",\"today\":\"2026-12-19\",\"revision\":4}");
        IdClock clock = clock();

        assertThat(clock.today()).isEqualTo(LocalDate.of(2026, 12, 19));
        assertThat(clock.today()).isEqualTo(LocalDate.of(2026, 12, 19));
        assertThat(infoCalls.get()).isEqualTo(1);
    }

    @Test
    void fallsBackToLocalDateWhenServerFailsAndRetriesLater() {
        infoStatus = 503;
        infoBody.set("{}");
        IdClock clock = clock();

        assertThat(clock.today()).isEqualTo(LocalDate.now());
        infoStatus = 200;
        infoBody.set("{\"today\":\"2026-05-01\"}");
        assertThat(clock.today()).isEqualTo(LocalDate.of(2026, 5, 1));
        assertThat(infoCalls.get()).isEqualTo(2);
    }

    @Test
    void fallsBackWhenTodayIsMissingOrMalformed() {
        infoBody.set("{\"timezone\":\"UTC\"}");
        assertThat(clock().today()).isEqualTo(LocalDate.now());

        infoBody.set("{\"today\":\"not-a-date\"}");
        assertThat(clock().today()).isEqualTo(LocalDate.now());
    }
}
