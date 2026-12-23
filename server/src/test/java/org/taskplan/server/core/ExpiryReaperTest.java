package org.taskplan.server.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.taskplan.server.core.ApiExceptions.NotFoundException;
import org.taskplan.server.core.ApiExceptions.VersionConflictException;
import org.taskplan.server.core.Event.EventType;
import org.taskplan.server.store.memory.InMemoryResourceStore;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/** Expiry with a fake clock: expired resources are absent, re-creating them works, and the reaper emits DELETED. */
class ExpiryReaperTest {

    private static final Instant T0 = Instant.parse("2026-12-19T09:00:00Z");
    private static final JsonMapper JSON = JsonMapper.builder().build();

    /** A clock whose time only moves when the test says so. */
    private static final class FakeClock extends Clock {
        private Instant now = T0;

        void advance(Duration d) {
            now = now.plus(d);
        }

        @Override
        public java.time.ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(java.time.ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }

    private final FakeClock clock = new FakeClock();
    private final ResourceStore store = new InMemoryResourceStore(clock);
    private final ExpiryReaper reaper = new ExpiryReaper(store);
    private final List<Event> events = new ArrayList<>();
    private final ResourceStore.Subscription watch = store.watch(0, events::add);

    @AfterEach
    void stop() {
        watch.close();
        reaper.close();
    }

    private Resource lease(String holder, Instant expire) {
        ObjectNode body = (ObjectNode) JSON.readTree("{\"holder\":\"" + holder + "\"}");
        return new Resource("lease", "proj", "t1", 0, T0, T0, "agent", "agent", Map.of(), expire, body);
    }

    private static ResourceKey key() {
        return new ResourceKey("lease", "proj", "t1");
    }

    @Test
    void expiredLeaseIsInvisibleAndTheReaperDeletesIt() {
        store.create(lease("a", T0.plusSeconds(30)));
        assertThat(store.get(key())).isPresent();

        clock.advance(Duration.ofSeconds(31));

        assertThat(store.get(key())).isEmpty();
        assertThat(store.list(ListQuery.all("lease")).items()).isEmpty();
        assertThat(reaper.sweep()).isEqualTo(1);
        assertThat(events).extracting(Event::type).containsExactly(EventType.ADDED, EventType.DELETED);
        assertThat(events.getLast().object().body().get("holder").stringValue()).isEqualTo("a");
        assertThat(store.expired()).isEmpty();
    }

    @Test
    void recreatingOverAnExpiredLeaseEmitsDeletedThenAdded() {
        store.create(lease("a", T0.plusSeconds(30)));
        clock.advance(Duration.ofSeconds(31));

        Resource replaced = store.create(lease("b", null));

        assertThat(replaced.body().get("holder").stringValue()).isEqualTo("b");
        assertThat(events).extracting(Event::type).containsExactly(EventType.ADDED, EventType.DELETED, EventType.ADDED);
        assertThat(events.getLast().version()).isEqualTo(replaced.version());
        assertThat(events.get(1).version()).isLessThan(events.get(2).version());
    }

    @Test
    void renewedBeforeExpiryKeepsTheLease() {
        Resource created = store.create(lease("a", T0.plusSeconds(30)));
        clock.advance(Duration.ofSeconds(20));

        store.update(lease("a", T0.plusSeconds(60)), created.version());
        clock.advance(Duration.ofSeconds(20));

        assertThat(reaper.sweep()).isZero();
        assertThat(store.get(key())).isPresent();
    }

    @Test
    void expireMutationRefusesResourcesThatAreStillLiveOrChanged() {
        Resource created = store.create(lease("a", T0.plusSeconds(30)));

        assertThatThrownBy(() -> store.commit(List.of(new Mutation.Expire(key(), created.version()))))
                .isInstanceOf(VersionConflictException.class);

        clock.advance(Duration.ofSeconds(31));
        assertThatThrownBy(() -> store.commit(List.of(new Mutation.Expire(key(), created.version() + 5))))
                .isInstanceOf(VersionConflictException.class);
        store.commit(List.of(new Mutation.Expire(key(), created.version())));
        assertThatThrownBy(() -> store.commit(List.of(new Mutation.Expire(key(), created.version()))))
                .isInstanceOf(NotFoundException.class);
    }

    @Test
    void onDemandReapRemovesOnlyTheExpiredKeyBeforeTheNextSweep() {
        store.create(lease("a", T0.plusSeconds(30)));
        ResourceKey other = new ResourceKey("lease", "proj", "t2");
        ObjectNode body = (ObjectNode) JSON.readTree("{\"holder\":\"b\"}");
        store.create(
                new Resource("lease", "proj", "t2", 0, T0, T0, "agent", "agent", Map.of(), T0.plusSeconds(3600), body));
        assertThat(reaper.reap(key())).isFalse();

        clock.advance(Duration.ofSeconds(31));

        assertThat(reaper.reap(key())).isTrue();
        assertThat(events).extracting(Event::type).containsExactly(EventType.ADDED, EventType.ADDED, EventType.DELETED);
        assertThat(events.getLast().object().body().get("holder").stringValue()).isEqualTo("a");
        assertThat(store.expired()).isEmpty();
        assertThat(store.get(other)).isPresent();
        assertThat(reaper.reap(key())).isFalse();
        assertThat(reaper.reap(new ResourceKey("lease", "proj", "absent"))).isFalse();
    }

    @Test
    void onDemandReapLeavesARenewedLeaseAlone() {
        Resource created = store.create(lease("a", T0.plusSeconds(30)));
        clock.advance(Duration.ofSeconds(20));
        store.update(lease("a", T0.plusSeconds(60)), created.version());
        clock.advance(Duration.ofSeconds(20));

        assertThat(reaper.reap(key())).isFalse();
        assertThat(store.get(key())).isPresent();
    }

    @Test
    void backgroundReaperDeletesWithinItsInterval() throws InterruptedException {
        store.create(lease("a", T0.plusSeconds(30)));
        clock.advance(Duration.ofSeconds(31));

        reaper.start(Duration.ofMillis(10));
        long deadline = System.currentTimeMillis() + 5_000;
        while (events.stream().noneMatch(e -> e.type() == EventType.DELETED) && System.currentTimeMillis() < deadline) {
            Thread.sleep(5);
        }
        assertThat(events).extracting(Event::type).contains(EventType.DELETED);
    }
}
