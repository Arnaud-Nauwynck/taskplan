package org.taskplan.server.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.taskplan.server.core.ApiExceptions.InvalidException;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

class AggregationTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private static Resource resource(int n, Instant created, String status) {
        ObjectNode body = JSON.createObjectNode();
        body.put("status", status);
        body.put("priority", n % 3);
        return new Resource("task", "p", "2026-12-22:" + n, n, created, created, "u", "u", null, null, body);
    }

    private static final Instant T0 = Instant.parse("2026-12-19T13:30:00Z");

    @Test
    void groupsByFieldsAndBucketsByUtcDay() {
        List<Resource> items = List.of(
                resource(1, T0, "started"),
                resource(2, T0.plusSeconds(60), "started"),
                resource(3, T0.plusSeconds(86_400), "started"),
                resource(4, T0, "completed"));
        Aggregation.Result plain =
                Aggregation.count(Aggregation.Request.parse("status", null, null, null, null), items);
        assertThat(plain.counts()).hasSize(2);
        assertThat(plain.counts().get(0).groupBy().get("status").asString()).isEqualTo("completed");
        assertThat(plain.counts().get(0).count()).isEqualTo(1);
        assertThat(plain.counts().get(1).count()).isEqualTo(3);

        Aggregation.Result byDay =
                Aggregation.count(Aggregation.Request.parse("status", "day", "createdTime", null, null), items);
        assertThat(byDay.counts())
                .extracting(Aggregation.Count::time)
                .containsExactly("2026-12-19", "2026-12-19", "2026-12-20");
        assertThat(byDay.counts().get(1).count()).isEqualTo(2);
    }

    @Test
    void weekAndMonthBucketsStartOnMondayAndFirstOfMonth() {
        // 2026-12-22 is a Tuesday; its ISO week starts on Monday 2026-12-21.
        List<Resource> items = List.of(resource(1, Instant.parse("2026-12-22T01:00:00Z"), "started"));
        assertThat(Aggregation.count(Aggregation.Request.parse(null, "week", null, null, null), items)
                        .counts()
                        .getFirst()
                        .time())
                .isEqualTo("2026-12-21");
        assertThat(Aggregation.count(Aggregation.Request.parse(null, "month", null, null, null), items)
                        .counts()
                        .getFirst()
                        .time())
                .isEqualTo("2026-12-01");
    }

    @Test
    void fromIsInclusiveAndToIsExclusive() {
        List<Resource> items = List.of(
                resource(1, Instant.parse("2026-12-19T00:00:00Z"), "a"),
                resource(2, Instant.parse("2026-12-20T00:00:00Z"), "a"));
        Aggregation.Result result =
                Aggregation.count(Aggregation.Request.parse(null, null, null, "2026-12-19", "2026-12-20"), items);
        assertThat(result.counts()).hasSize(1);
        assertThat(result.counts().getFirst().count()).isEqualTo(1);
    }

    @Test
    void rejectsTooManyBuckets() {
        List<Resource> items = new ArrayList<>();
        for (int i = 0; i <= Aggregation.MAX_BUCKETS; i++) {
            items.add(resource(i, T0, "s" + i));
        }
        assertThatThrownBy(() -> Aggregation.count(Aggregation.Request.parse("status", null, null, null, null), items))
                .isInstanceOf(InvalidException.class)
                .hasMessageContaining("too-many-buckets");
    }

    @Test
    void rejectsBadRequests() {
        assertThatThrownBy(() -> Aggregation.Request.parse("a,b,c", null, null, null, null))
                .isInstanceOf(InvalidException.class);
        assertThatThrownBy(() -> Aggregation.Request.parse(null, "fortnight", null, null, null))
                .isInstanceOf(InvalidException.class);
        assertThatThrownBy(() -> Aggregation.Request.parse(null, null, "title", null, null))
                .isInstanceOf(InvalidException.class);
        assertThatThrownBy(() -> Aggregation.Request.parse(null, null, null, "2026-12-20", "2026-12-19"))
                .isInstanceOf(InvalidException.class);
        assertThatThrownBy(() -> Aggregation.Request.parse(null, null, null, "yesterday", null))
                .isInstanceOf(InvalidException.class);
    }
}
