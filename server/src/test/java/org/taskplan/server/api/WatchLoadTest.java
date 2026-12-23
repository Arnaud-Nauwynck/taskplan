package org.taskplan.server.api;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.lang.management.ManagementFactory;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import org.taskplan.server.TestDataDir;
import org.taskplan.server.watch.WatchHub;

/**
 * A thousand idle watches stay cheap, and all of them still get an event. The measured heap covers both ends of each
 * connection (the client sockets live in this JVM), so it overstates the server's share. Measured on 2026-12-22 (JDK 25):
 * about 130 KiB per watch, most of it Tomcat's per-connection buffers. The budget leaves room for GC noise.
 */
@SpringBootTest(webEnvironment = WebEnvironment.RANDOM_PORT)
@Timeout(120)
class WatchLoadTest extends HttpApiTest {

    private static final Logger LOG = LoggerFactory.getLogger(WatchLoadTest.class);
    private static final int WATCHES = 1000;
    private static final long BUDGET_BYTES_PER_WATCH = 256 * 1024;

    @Autowired
    WatchHub hub;

    @Test
    void aThousandIdleWatchesStayWithinTheMemoryBudget() throws Exception {
        ensurePlan("load");
        ensureType("{\"id\":\"load-item\",\"idStrategy\":\"name\",\"scope\":\"plan\"}");
        List<Socket> sockets = new ArrayList<>();
        List<BufferedReader> readers = new ArrayList<>();
        try {
            long heapBefore = usedHeap();
            int threadsBefore = ManagementFactory.getThreadMXBean().getThreadCount();
            byte[] request = ("GET /api/v1/plans/load/load-item?watch=true HTTP/1.1\r\nHost: localhost\r\n"
                            + "Authorization: Bearer " + TestDataDir.ADMIN_TOKEN + "\r\n\r\n")
                    .getBytes(StandardCharsets.US_ASCII);
            for (int i = 0; i < WATCHES; i++) {
                Socket socket = new Socket("localhost", port);
                sockets.add(socket);
                socket.getOutputStream().write(request);
                socket.getOutputStream().flush();
                BufferedReader reader =
                        new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8), 256);
                readers.add(reader);
                readUntil(reader, "BOOKMARK");
            }
            assertThat(hub.subscriberCount()).isGreaterThanOrEqualTo(WATCHES);
            long perWatch = (usedHeap() - heapBefore) / WATCHES;
            LOG.info(
                    "{} idle watches: {} KiB heap each, {} more platform threads",
                    WATCHES,
                    perWatch / 1024,
                    ManagementFactory.getThreadMXBean().getThreadCount() - threadsBefore);
            assertThat(perWatch).isLessThan(BUDGET_BYTES_PER_WATCH);

            long start = System.nanoTime();
            assertThat(send("POST", "/api/v1/plans/load/load-item", JSON_TYPE, null, "{\"id\":\"one\"}")
                            .statusCode())
                    .isEqualTo(201);
            for (BufferedReader reader : readers) {
                readUntil(reader, "\"ADDED\"");
            }
            LOG.info("one event reached {} watches in {} ms", WATCHES, (System.nanoTime() - start) / 1_000_000);
        } finally {
            for (Socket socket : sockets) {
                socket.close();
            }
        }
    }

    private static void readUntil(BufferedReader reader, String text) throws IOException {
        String line = reader.readLine();
        while (!line.contains(text)) {
            line = reader.readLine();
        }
    }

    private static long usedHeap() throws InterruptedException {
        for (int i = 0; i < 3; i++) {
            System.gc();
            Thread.sleep(100);
        }
        Runtime runtime = Runtime.getRuntime();
        return runtime.totalMemory() - runtime.freeMemory();
    }
}
