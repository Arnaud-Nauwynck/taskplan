package org.taskplan.server.logging;

import static org.assertj.core.api.Assertions.assertThat;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

class RequestLogFilterTest {

    private static final String TOKEN = "tp_SecretTokenThatMustNeverBeLogged0123456789";

    private final RequestLogFilter filter = new RequestLogFilter();
    private final ListAppender<ILoggingEvent> appender = new ListAppender<>();
    private Logger access;

    @BeforeEach
    void attachAppender() {
        access = (Logger) LoggerFactory.getLogger(RequestLogFilter.ACCESS_LOGGER);
        appender.start();
        access.addAppender(appender);
    }

    @AfterEach
    void detachAppender() {
        access.detachAppender(appender);
        MDC.clear();
    }

    @Test
    void accessLineCarriesRequestContextAndNoSecrets() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/v1/plans/p1/task/t1");
        request.setQueryString("token=" + TOKEN);
        request.addHeader("Authorization", "Bearer " + TOKEN);
        request.addHeader("X-Request-Id", "req-42");
        request.addHeader("traceparent", "00-0af7651916cd43dd8448eb211c80319c-b7ad6b7169203331-01");
        MockHttpServletResponse response = new MockHttpServletResponse();

        filter.doFilter(request, response, (req, res) -> {
            RequestLogFilter.putPrincipal("user:admin");
            response.setStatus(200);
            response.setHeader("ETag", "\"7\"");
        });

        assertThat(response.getHeader("X-Request-Id")).isEqualTo("req-42");
        List<ILoggingEvent> events = appender.list;
        assertThat(events).hasSize(1);
        ILoggingEvent event = events.getFirst();
        assertThat(event.getMDCPropertyMap())
                .containsEntry("requestId", "req-42")
                .containsEntry("traceId", "0af7651916cd43dd8448eb211c80319c")
                .containsEntry("method", "GET")
                .containsEntry("path", "/api/v1/plans/p1/task/t1")
                .containsEntry("status", "200")
                .containsEntry("principal", "user:admin")
                .containsEntry("plan", "p1")
                .containsEntry("type", "task")
                .containsEntry("id", "t1")
                .containsEntry("revision", "7")
                .containsKey("latencyMs");
        assertThat(event.getFormattedMessage()).doesNotContain(TOKEN);
        assertThat(event.getMDCPropertyMap().toString()).doesNotContain(TOKEN).doesNotContain("token=");
        assertThat(MDC.getMDCAdapter().getCopyOfContextMap()).isNullOrEmpty();
    }

    @Test
    void unsafeRequestIdIsReplacedAndListPathHasNoId() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/v1/plans/p1/task");
        request.addHeader("X-Request-Id", "bad id with spaces\n");
        MockHttpServletResponse response = new MockHttpServletResponse();

        filter.doFilter(request, response, new MockFilterChain());

        String requestId = response.getHeader("X-Request-Id");
        assertThat(requestId).isNotEqualTo("bad id with spaces\n").matches("[0-9a-f-]{36}");
        ILoggingEvent event = appender.list.getFirst();
        assertThat(event.getMDCPropertyMap())
                .containsEntry("requestId", requestId)
                .containsEntry("plan", "p1")
                .containsEntry("type", "task")
                .doesNotContainKey("id")
                .doesNotContainKey("revision")
                .doesNotContainKey("principal")
                .doesNotContainKey("traceId");
    }

    @Test
    void malformedHeadersAreIgnored() {
        assertThat(RequestLogFilter.traceId("00-short-b7ad6b7169203331-01")).isNull();
        assertThat(RequestLogFilter.revision("7")).isNull();
        assertThat(RequestLogFilter.revision("\"7\"")).isEqualTo("7");
    }
}
