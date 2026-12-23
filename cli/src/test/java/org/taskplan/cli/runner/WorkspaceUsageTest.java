package org.taskplan.cli.runner;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.taskplan.cli.runner.WorkspaceUsage.Access;
import org.taskplan.cli.runner.WorkspaceUsage.Admission;
import org.taskplan.client.model.Resource;

class WorkspaceUsageTest {

    private static final String PLAN = "proj";
    private static final String WORKSPACE = "host1/pool-a/slot-1";
    private static final int THREADS = 10;

    private RunnerTest.FakeApi api;
    private WorkspaceUsage usage;

    @BeforeEach
    void setUp() {
        // The first reads of the concurrent admissions meet at a barrier, so they all see the same version.
        CyclicBarrier firstReads = new CyclicBarrier(THREADS);
        ThreadLocal<Boolean> met = ThreadLocal.withInitial(() -> false);
        api = new RunnerTest.FakeApi() {
            @Override
            public Resource get(String plan, String type, String id) {
                // Not synchronized: patch() reads through here while it holds the monitor.
                Resource found = super.get(plan, type, id);
                if (Thread.currentThread().isVirtual() && !Thread.holdsLock(this) && !met.get()) {
                    met.set(true);
                    try {
                        firstReads.await(10, TimeUnit.SECONDS);
                    } catch (Exception e) {
                        throw new IllegalStateException(e);
                    }
                }
                return found;
            }
        };
        api.putWorkspacePhase(WORKSPACE, "idle");
        usage = new WorkspaceUsage(api, PLAN);
    }

    private String phase() {
        return String.valueOf(
                api.get(PLAN, "workspace", WORKSPACE).additionalProperties().get("phase"));
    }

    private List<String> admitConcurrently(Access access) throws Exception {
        List<String> admitted = new ArrayList<>();
        try (ExecutorService threads = Executors.newVirtualThreadPerTaskExecutor()) {
            List<String> runs = IntStream.rangeClosed(1, THREADS)
                    .mapToObj(n -> "2026-12-22:" + n)
                    .toList();
            List<Future<Admission>> results = runs.stream()
                    .map(run -> threads.submit(() -> usage.tryAdmit(WORKSPACE, run, access)))
                    .toList();
            for (int i = 0; i < THREADS; i++) {
                if (results.get(i).get() == Admission.ADMITTED) {
                    admitted.add(runs.get(i));
                }
            }
        }
        return admitted;
    }

    @Test
    void exactlyOneOfConcurrentReadWriteAdmissionsWins() throws Exception {
        List<String> admitted = admitConcurrently(Access.READ_WRITE);

        assertThat(admitted).hasSize(1);
        assertThat(phase()).isEqualTo("busy");
        assertThat(usage.tryAdmit(WORKSPACE, admitted.get(0), Access.READ_WRITE))
                .isEqualTo(Admission.ADMITTED);
        assertThat(usage.tryAdmit(WORKSPACE, "2026-12-22:20", Access.READ_ONLY)).isEqualTo(Admission.WAIT);

        usage.release(WORKSPACE, admitted.get(0));

        assertThat(phase()).isEqualTo("cleaning");
        assertThat(usage.tryAdmit(WORKSPACE, "2026-12-22:20", Access.READ_ONLY)).isEqualTo(Admission.WAIT);
    }

    @Test
    void readOnlyAdmissionsCoexistAndAReadWriteRunWaitsForThem() throws Exception {
        List<String> admitted = admitConcurrently(Access.READ_ONLY);

        assertThat(admitted).hasSize(THREADS);
        assertThat(phase()).isEqualTo("idle");
        try (ExecutorService thread = Executors.newSingleThreadExecutor()) {
            CountDownLatch started = new CountDownLatch(1);
            Future<Boolean> writer = thread.submit(() -> {
                started.countDown();
                return usage.awaitAdmission(WORKSPACE, "2026-12-22:20", Access.READ_WRITE, Duration.ofMillis(10));
            });
            started.await();
            admitted.subList(1, THREADS).forEach(run -> usage.release(WORKSPACE, run));
            assertThat(usage.tryAdmit(WORKSPACE, "2026-12-22:20", Access.READ_WRITE))
                    .isEqualTo(Admission.WAIT);
            assertThat(writer.isDone()).isFalse();

            usage.release(WORKSPACE, admitted.get(0));

            assertThat(writer.get(10, TimeUnit.SECONDS)).isTrue();
        }
        assertThat(phase()).isEqualTo("busy");
    }

    @Test
    void drainingAndBrokenWorkspacesTakeNoRun() {
        for (String phase : List.of("draining", "broken")) {
            api.putWorkspacePhase(WORKSPACE, phase);

            assertThat(usage.tryAdmit(WORKSPACE, "2026-12-22:1", Access.READ_ONLY))
                    .isEqualTo(Admission.UNAVAILABLE);
        }
    }
}
