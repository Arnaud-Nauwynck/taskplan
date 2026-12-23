package org.taskplan.operator;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.taskplan.operator.FakeLeaseApi.ManualClock;

class LeaderElectorTest {

    private static final Duration TTL = Duration.ofSeconds(30);
    private static final String OP = "scheduler";
    private static final String LEASE = "operator.scheduler";

    private final ManualClock clock = new ManualClock(Instant.parse("2026-12-22T10:00:00Z"));
    private final FakeLeaseApi api = new FakeLeaseApi(clock);

    /** Records the changes of leadership of one replica. */
    private static final class Recorder implements LeaderElector.Listener {
        final List<String> events = new ArrayList<>();

        @Override
        public void startedLeading() {
            events.add("start");
        }

        @Override
        public void stoppedLeading() {
            events.add("stop");
        }
    }

    private LeaderElector elector(String principal, Recorder recorder) {
        return new LeaderElector(api.as(principal), OP, TTL, clock, recorder);
    }

    @Test
    void leaseIdIsTheOperatorName() {
        assertThat(LeaderElector.leaseId(OP)).isEqualTo(LEASE);
    }

    @Test
    void theFirstReplicaLeadsAndTheSecondWaits() {
        Recorder a = new Recorder();
        Recorder b = new Recorder();
        LeaderElector ea = elector("replica-a", a);
        LeaderElector eb = elector("replica-b", b);

        ea.tick();
        eb.tick();

        assertThat(ea.isLeader()).isTrue();
        assertThat(eb.isLeader()).isFalse();
        assertThat(a.events).containsExactly("start");
        assertThat(b.events).isEmpty();
        assertThat(api.holderOf(LEASE)).isEqualTo("replica-a");
    }

    @Test
    void renewalKeepsTheLeaseAliveAcrossTtls() {
        Recorder a = new Recorder();
        Recorder b = new Recorder();
        LeaderElector ea = elector("replica-a", a);
        LeaderElector eb = elector("replica-b", b);
        ea.tick();

        for (int i = 0; i < 10; i++) {
            clock.advance(TTL.dividedBy(3));
            ea.tick();
            eb.tick();
        }

        assertThat(ea.isLeader()).isTrue();
        assertThat(eb.isLeader()).isFalse();
        assertThat(a.events).containsExactly("start");
    }

    @Test
    void followerTakesOverAfterTheLeaseExpiresAndTheOldLeaderStops() {
        Recorder a = new Recorder();
        Recorder b = new Recorder();
        LeaderElector ea = elector("replica-a", a);
        LeaderElector eb = elector("replica-b", b);
        ea.tick();

        // replica-a stops renewing (crashed): its lease expires on the server clock
        clock.advance(TTL.plusSeconds(1));
        eb.tick();
        assertThat(eb.isLeader()).isTrue();

        // when replica-a comes back, its renewal is refused: it stops leading
        ea.tick();
        assertThat(ea.isLeader()).isFalse();
        assertThat(a.events).containsExactly("start", "stop");
        assertThat(b.events).containsExactly("start");
        assertThat(api.holderOf(LEASE)).isEqualTo("replica-b");
    }

    @Test
    void failedRenewalsKeepLeadershipWithinOneTtlAndDropItAfterwards() {
        Recorder a = new Recorder();
        LeaderElector ea = elector("replica-a", a);
        ea.tick();

        api.failPatches(true);
        clock.advance(TTL.dividedBy(3));
        ea.tick();
        assertThat(ea.isLeader()).as("one failed renewal, still inside the ttl").isTrue();

        clock.advance(TTL);
        ea.tick();
        assertThat(ea.isLeader()).as("no renewal for a whole ttl").isFalse();
        assertThat(a.events).containsExactly("start", "stop");
    }

    @Test
    void closingTheLeaderReleasesTheLeaseForAFollower() {
        Recorder a = new Recorder();
        Recorder b = new Recorder();
        LeaderElector ea = elector("replica-a", a);
        LeaderElector eb = elector("replica-b", b);
        ea.tick();
        eb.tick();
        assertThat(eb.isLeader()).isFalse();

        ea.close();
        assertThat(api.hasLease(LEASE)).isFalse();
        eb.tick();

        assertThat(eb.isLeader()).isTrue();
        assertThat(a.events).containsExactly("start", "stop");
    }

    @Test
    void renewPeriodIsAThirdOfTheTtl() {
        LeaderElector ea = elector("replica-a", new Recorder());

        assertThat(ea.renewPeriod()).isEqualTo(Duration.ofSeconds(10));
    }

    @Test
    void rejectsANonPositiveTtl() {
        org.assertj.core.api.Assertions.assertThatThrownBy(
                        () -> new LeaderElector(api.as("a"), OP, Duration.ZERO, clock, new Recorder()))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
