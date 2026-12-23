package org.taskplan.server.ratelimit;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.taskplan.server.TaskplanProperties;
import org.taskplan.server.TaskplanProperties.RateLimit;
import org.taskplan.server.TaskplanProperties.RateLimit.Limits;
import org.taskplan.server.TaskplanProperties.RateLimit.PrincipalClass;
import org.taskplan.server.security.Principal;
import org.taskplan.server.security.Principals;

/** The per-principal buckets applied on the request path (the filter only sees authenticated principals). */
class RateLimitFilterTest {

    private final RateLimiterTest.ManualClock clock = new RateLimiterTest.ManualClock();

    /** Limits of one request per second and a burst of one, for reads and writes, so the tests can count them. */
    private static final Limits TIGHT = new Limits(1.0, 1, 1.0, 1);

    private static RateLimit settings(Map<String, PrincipalClass> overrides) {
        return new RateLimit(true, TIGHT, TIGHT, TIGHT, overrides, 20);
    }

    /** Runs one request as {@code principal} through the filter and returns the response. */
    private MockHttpServletResponse call(RateLimitFilter filter, String method, String path, Principal principal) {
        MockHttpServletRequest request = new MockHttpServletRequest(method, path);
        MockHttpServletResponse response = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();
        run(
                () -> {
                    try {
                        filter.doFilter(request, response, chain);
                    } catch (IOException | jakarta.servlet.ServletException e) {
                        throw new IllegalStateException(e);
                    }
                    return null;
                },
                principal);
        return response;
    }

    private static void run(Supplier<Void> action, Principal principal) {
        Principals.runAs(principal, action);
    }

    @Test
    void requestOverTheBucketIsRefusedWith429ProblemAndRetryAfter() {
        RateLimitFilter filter = new RateLimitFilter(settings(Map.of()), clock);
        Principal agent = new Principal(Principal.PrincipalKind.SERVICE_ACCOUNT, "runner-1", java.util.Set.of());

        MockHttpServletResponse first = call(filter, "GET", "/api/v1/plans/p/task", agent);
        assertThat(first.getStatus()).isEqualTo(200);

        MockHttpServletResponse refused = call(filter, "GET", "/api/v1/plans/p/task", agent);
        assertThat(refused.getStatus()).isEqualTo(429);
        assertThat(refused.getHeader(HttpHeaders.RETRY_AFTER)).isEqualTo("1");
        assertThat(refused.getContentType()).startsWith("application/problem+json");
        assertThat(new String(refused.getContentAsByteArray(), StandardCharsets.UTF_8))
                .contains("\"code\":\"too_many_requests\"")
                .contains("\"status\":429")
                .contains("\"instance\":\"/api/v1/plans/p/task\"");

        clock.advance(Duration.ofSeconds(1));
        assertThat(call(filter, "GET", "/api/v1/plans/p/task", agent).getStatus())
                .isEqualTo(200);
    }

    @Test
    void readsAndWritesHaveSeparateBuckets() {
        RateLimitFilter filter = new RateLimitFilter(settings(Map.of()), clock);
        Principal human = Principal.user("arnaud");

        assertThat(call(filter, "GET", "/api/v1/plans/p/task", human).getStatus())
                .isEqualTo(200);
        assertThat(call(filter, "GET", "/api/v1/plans/p/task", human).getStatus())
                .isEqualTo(429);
        // The write bucket of the same principal is untouched by the reads.
        assertThat(call(filter, "POST", "/api/v1/plans/p/task", human).getStatus())
                .isEqualTo(200);
        assertThat(call(filter, "DELETE", "/api/v1/plans/p/task/x", human).getStatus())
                .isEqualTo(429);
    }

    @Test
    void principalsHaveSeparateBuckets() {
        RateLimitFilter filter = new RateLimitFilter(settings(Map.of()), clock);
        Principal a = Principal.user("a");
        Principal b = Principal.user("b");

        assertThat(call(filter, "GET", "/api/v1/info", a).getStatus()).isEqualTo(200);
        assertThat(call(filter, "GET", "/api/v1/info", a).getStatus()).isEqualTo(429);
        assertThat(call(filter, "GET", "/api/v1/info", b).getStatus()).isEqualTo(200);
    }

    @Test
    void classOfUserIsHumanAndServiceAccountIsAgentUnlessConfigured() {
        RateLimitFilter filter =
                new RateLimitFilter(settings(Map.of("service-account:runner-1", PrincipalClass.OPERATOR)), clock);

        assertThat(filter.classOf(Principal.user("arnaud"))).isEqualTo(PrincipalClass.HUMAN);
        assertThat(filter.classOf(new Principal(Principal.PrincipalKind.SERVICE_ACCOUNT, "ci", java.util.Set.of())))
                .isEqualTo(PrincipalClass.AGENT);
        assertThat(filter.classOf(
                        new Principal(Principal.PrincipalKind.SERVICE_ACCOUNT, "runner-1", java.util.Set.of())))
                .isEqualTo(PrincipalClass.OPERATOR);
    }

    @Test
    void theConfiguredLimitsOfTheClassApply() {
        // Agents are tight, operators are generous: the same number of calls differs by class.
        Limits agent = new Limits(1.0, 1, 1.0, 1);
        Limits operator = new Limits(100.0, 3, 100.0, 3);
        RateLimit settings = new RateLimit(
                true, agent, operator, null, Map.of("service-account:runner-1", PrincipalClass.OPERATOR), 20);
        RateLimitFilter filter = new RateLimitFilter(settings, clock);
        Principal runner = new Principal(Principal.PrincipalKind.SERVICE_ACCOUNT, "runner-1", java.util.Set.of());
        Principal ci = new Principal(Principal.PrincipalKind.SERVICE_ACCOUNT, "ci", java.util.Set.of());

        for (int i = 0; i < 3; i++) {
            assertThat(call(filter, "GET", "/api/v1/info", runner).getStatus()).isEqualTo(200);
        }
        assertThat(call(filter, "GET", "/api/v1/info", ci).getStatus()).isEqualTo(200);
        assertThat(call(filter, "GET", "/api/v1/info", ci).getStatus()).isEqualTo(429);
    }

    @Test
    void unauthenticatedAndNonApiPathsPassThrough() {
        RateLimitFilter filter = new RateLimitFilter(settings(Map.of()), clock);
        // No principal: the authorization step answers, not the limiter, however many requests come in.
        for (int i = 0; i < 5; i++) {
            MockHttpServletResponse response = new MockHttpServletResponse();
            try {
                filter.doFilter(new MockHttpServletRequest("GET", "/api/v1/info"), response, new MockFilterChain());
            } catch (IOException | jakarta.servlet.ServletException e) {
                throw new IllegalStateException(e);
            }
            assertThat(response.getStatus()).isEqualTo(200);
        }
        MockHttpServletResponse health = new MockHttpServletResponse();
        try {
            filter.doFilter(new MockHttpServletRequest("GET", "/actuator/health"), health, new MockFilterChain());
        } catch (IOException | jakarta.servlet.ServletException e) {
            throw new IllegalStateException(e);
        }
        assertThat(health.getStatus()).isEqualTo(200);
        // Actuator endpoints are not limited even for an authenticated principal.
        for (int i = 0; i < 5; i++) {
            assertThat(call(filter, "GET", "/actuator/health", Principal.user("a"))
                            .getStatus())
                    .isEqualTo(200);
        }
    }

    @Test
    void disabledLimitsLetEverythingThrough() {
        RateLimit off = new RateLimit(false, TIGHT, TIGHT, TIGHT, Map.of(), 20);
        RateLimitFilter filter = new RateLimitFilter(off, clock);
        for (int i = 0; i < 5; i++) {
            assertThat(call(filter, "GET", "/api/v1/info", Principal.user("a")).getStatus())
                    .isEqualTo(200);
        }
    }

    @Test
    void defaultsMatchThePrdTable() {
        TaskplanProperties.RateLimit defaults = new RateLimit(true, null, null, null, null, 20);
        assertThat(defaults.limitsFor(PrincipalClass.AGENT).writesPerSecond()).isEqualTo(10.0);
        assertThat(defaults.limitsFor(PrincipalClass.AGENT).writesBurst()).isEqualTo(50);
        assertThat(defaults.limitsFor(PrincipalClass.AGENT).readsPerSecond()).isEqualTo(50.0);
        assertThat(defaults.limitsFor(PrincipalClass.AGENT).readsBurst()).isEqualTo(200);
        assertThat(defaults.limitsFor(PrincipalClass.OPERATOR).writesBurst()).isEqualTo(200);
        assertThat(defaults.limitsFor(PrincipalClass.OPERATOR).readsBurst()).isEqualTo(500);
        assertThat(defaults.limitsFor(PrincipalClass.HUMAN).writesPerSecond()).isEqualTo(5.0);
        assertThat(defaults.limitsFor(PrincipalClass.HUMAN).readsBurst()).isEqualTo(100);
    }
}
