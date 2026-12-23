package org.taskplan.server.api;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.net.http.HttpResponse;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.test.annotation.DirtiesContext;

/**
 * Lease renewal over HTTP with If-Match, and expiry judged by the server clock (PRD-technical.md, Leases and expiry).
 *
 * <p>Runs in a context of its own whose {@link Clock} is a fake that only moves when the test says so, so the lease's
 * {@code expireTime} (server now + ttl) and the reads after it are deterministic.
 */
@SpringBootTest(webEnvironment = WebEnvironment.RANDOM_PORT)
@Import(LeaseRenewApiTest.FakeClockConfig.class)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class LeaseRenewApiTest extends HttpApiTest {

    private static final String PLAN = "lease-renew";
    private static final Instant T0 = Instant.parse("2026-12-22T09:00:00Z");
    private static final MovableClock CLOCK = new MovableClock(T0);

    /** Replaces the server clock for this context: the bean the store, the lease hook and the reaper all inject. */
    @TestConfiguration(proxyBeanMethods = false)
    static class FakeClockConfig {
        @Bean
        @Primary
        Clock fakeClock() {
            return CLOCK;
        }
    }

    /** A clock whose time only moves when the test advances it. */
    static final class MovableClock extends Clock {
        private volatile Instant now;

        MovableClock(Instant start) {
            this.now = start;
        }

        void advance(Duration by) {
            now = now.plus(by);
        }

        void reset(Instant at) {
            now = at;
        }

        @Override
        public ZoneId getZone() {
            return java.time.ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }

    private static String leasePath(String task) {
        return "/api/v1/plans/" + PLAN + "/lease/" + task;
    }

    @BeforeEach
    void setUp() throws IOException, InterruptedException {
        CLOCK.reset(T0);
        ensurePlan(PLAN);
    }

    private HttpResponse<String> claim(String task, String ttl) throws IOException, InterruptedException {
        return send(
                "POST",
                "/api/v1/plans/" + PLAN + "/lease",
                JSON_TYPE,
                null,
                "{\"id\":\"" + task + "\",\"resourceType\":\"task\",\"ttl\":\"" + ttl + "\"}");
    }

    private HttpResponse<String> renew(String task, String etag, String ttl) throws IOException, InterruptedException {
        return send("PATCH", leasePath(task), PATCH_TYPE, etag, "{\"ttl\":\"" + ttl + "\"}");
    }

    private HttpResponse<String> get(String task) throws IOException, InterruptedException {
        return send("GET", leasePath(task), null, null, null);
    }

    private static String etag(HttpResponse<String> response) {
        return response.headers().firstValue("ETag").orElseThrow();
    }

    private static Instant expireTime(HttpResponse<String> response) {
        return Instant.parse(JSON.readTree(response.body()).get("expireTime").stringValue());
    }

    @Test
    void renewWithIfMatchExtendsTheLeaseFromTheServerClock() throws IOException, InterruptedException {
        String task = createDay(PLAN, "task", "{\"title\":\"renew\",\"spec\":\"s\"}");
        HttpResponse<String> claimed = claim(task, "PT30S");
        assertThat(claimed.statusCode()).as(claimed.body()).isEqualTo(201);
        assertThat(expireTime(claimed)).isEqualTo(T0.plusSeconds(30));
        String first = etag(claimed);

        // 20 s in: renewing with the current version extends the lease from the server's now, not the client's.
        CLOCK.advance(Duration.ofSeconds(20));
        HttpResponse<String> renewed = renew(task, first, "PT30S");
        assertThat(renewed.statusCode()).as(renewed.body()).isEqualTo(200);
        assertThat(expireTime(renewed)).isEqualTo(T0.plusSeconds(50));
        String second = etag(renewed);
        assertThat(second).isNotEqualTo(first);

        // 40 s in: the original 30 s would have ended at 30 s, the renewed lease is still live.
        CLOCK.advance(Duration.ofSeconds(20));
        assertThat(get(task).statusCode()).isEqualTo(200);

        // A renewal with the version it was claimed at is a conflict, and changes nothing.
        HttpResponse<String> stale = renew(task, first, "PT30S");
        assertThat(stale.statusCode()).as(stale.body()).isEqualTo(409);
        assertThat(expireTime(get(task))).isEqualTo(T0.plusSeconds(50));

        // 60 s in: past the renewed expiry, the lease is absent to reads and to renewals.
        CLOCK.advance(Duration.ofSeconds(20));
        assertThat(get(task).statusCode()).isEqualTo(404);
        assertThat(renew(task, second, "PT30S").statusCode()).isEqualTo(404);

        // Re-claiming over the expired lease succeeds.
        HttpResponse<String> reclaimed = claim(task, "PT30S");
        assertThat(reclaimed.statusCode()).as(reclaimed.body()).isEqualTo(201);
        assertThat(expireTime(reclaimed)).isEqualTo(T0.plusSeconds(90));
    }

    @Test
    void renewWithoutIfMatchOnAFreshLeaseIsAccepted() throws IOException, InterruptedException {
        String task = createDay(PLAN, "task", "{\"title\":\"plain\",\"spec\":\"s\"}");
        assertThat(claim(task, "PT30S").statusCode()).isEqualTo(201);

        HttpResponse<String> renewed = send("PATCH", leasePath(task), PATCH_TYPE, null, "{\"ttl\":\"PT60S\"}");
        assertThat(renewed.statusCode()).as(renewed.body()).isEqualTo(200);
    }
}
