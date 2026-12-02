package io.github.dornol.idkit.worker;

import io.github.dornol.idkit.IdGenerator;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Exercises the all-options {@code create} factory exactly as Java callers see it. */
class RecoveringLeasedIdGeneratorJavaTest {

    private final List<ScheduledExecutorService> executors = new ArrayList<>();
    private final List<AutoCloseable> generators = new ArrayList<>();

    @AfterEach
    void tearDown() throws Exception {
        for (AutoCloseable generator : generators) generator.close();
        for (ScheduledExecutorService executor : executors) executor.shutdownNow();
    }

    @Test
    void recoveryRunsOnTheDedicatedRecoveryScheduler() {
        ScheduledExecutorService heartbeat = executor("java-heartbeat");
        ScheduledExecutorService recovery = executor("java-recovery");
        TestLease lost = new TestLease(1, false);
        TestLease replacement = new TestLease(2, true);
        List<String> acquireThreads = new CopyOnWriteArrayList<>();

        RecoveringLeasedIdGenerator<Integer> generator = track(RecoveringLeasedIdGenerator.create(
                lost, generatorFor(lost), heartbeat, recovery,
                10L, 0L, 10L,
                () -> {
                    acquireThreads.add(Thread.currentThread().getName());
                    return replacement;
                },
                RecoveringLeasedIdGeneratorJavaTest::generatorFor,
                NoopLeaseRecoveryMetrics.INSTANCE));

        eventually(() -> generator.getCurrentLease() == replacement);
        assertEquals(2, generator.nextId());
        assertTrue(acquireThreads.stream().allMatch(name -> name.startsWith("java-recovery")),
                "recovery must run on the recovery scheduler: " + acquireThreads);
    }

    @Test
    void consecutiveFailuresBackOffExponentiallyUpToTheCap() {
        ScheduledExecutorService scheduler = executor("java-backoff");
        TestLease lost = new TestLease(1, false);
        TestLease replacement = new TestLease(2, true);
        List<Long> attemptNanos = new CopyOnWriteArrayList<>();
        AtomicInteger attempts = new AtomicInteger();

        RecoveringLeasedIdGenerator<Integer> generator = track(RecoveringLeasedIdGenerator.create(
                lost, generatorFor(lost), scheduler, scheduler,
                30L, 0L, 120L,
                () -> {
                    attemptNanos.add(System.nanoTime());
                    if (attempts.incrementAndGet() <= 4) throw new IllegalStateException("backend down");
                    return replacement;
                },
                RecoveringLeasedIdGeneratorJavaTest::generatorFor,
                NoopLeaseRecoveryMetrics.INSTANCE));

        eventually(() -> generator.getCurrentLease() == replacement);
        assertEquals(5, attemptNanos.size());
        // After n consecutive failures the next delay is min(30 * 2^(n-1), 120) ms:
        // 30, 60, 120, then capped at 120. A scheduler never fires early, so these are lower bounds.
        long[] expectedMinimumGaps = {30, 60, 120, 120};
        for (int i = 0; i < expectedMinimumGaps.length; i++) {
            long gapMillis = TimeUnit.NANOSECONDS.toMillis(attemptNanos.get(i + 1) - attemptNanos.get(i));
            assertTrue(gapMillis >= expectedMinimumGaps[i] - 2,
                    "gap " + i + " was " + gapMillis + " ms, expected >= " + expectedMinimumGaps[i]);
        }
        assertEquals(4L, generator.getRecoveryFailures());
    }

    @Test
    void retryJitterDelaysAttemptsBeyondTheBaseDelay() {
        // Base delay 1 ms with up to 200 ms of jitter. If jitter were ignored every first attempt
        // would land within a few ms; the chance that all eight land within 20 ms with jitter
        // applied is (21/201)^8 < 1e-7.
        List<Long> firstAttemptDelays = Collections.synchronizedList(new ArrayList<>());
        for (int i = 0; i < 8; i++) {
            ScheduledExecutorService scheduler = executor("java-jitter-" + i);
            TestLease lost = new TestLease(1, false);
            long createdAt = System.nanoTime();
            List<Long> observed = new CopyOnWriteArrayList<>();
            track(RecoveringLeasedIdGenerator.create(
                    lost, generatorFor(lost), scheduler, scheduler,
                    1L, 200L, 1L,
                    () -> {
                        observed.add(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - createdAt));
                        return new TestLease(2, true);
                    },
                    RecoveringLeasedIdGeneratorJavaTest::generatorFor,
                    NoopLeaseRecoveryMetrics.INSTANCE));
            eventually(() -> !observed.isEmpty());
            firstAttemptDelays.add(observed.get(0));
        }
        assertTrue(firstAttemptDelays.stream().anyMatch(delay -> delay > 20),
                "jitter must spread first attempts: " + firstAttemptDelays);
        assertTrue(firstAttemptDelays.stream().allMatch(delay -> delay <= 1_000),
                "jitter is bounded by retry delay + jitter: " + firstAttemptDelays);
    }

    @Test
    void rejectsInvalidRecoveryOptions() {
        ScheduledExecutorService scheduler = executor("java-validation");
        TestLease lease = new TestLease(1, true);
        assertThrows(IllegalArgumentException.class, () -> RecoveringLeasedIdGenerator.create(
                lease, generatorFor(lease), scheduler, scheduler,
                100L, 0L, 50L, // max < base delay
                () -> lease, RecoveringLeasedIdGeneratorJavaTest::generatorFor, NoopLeaseRecoveryMetrics.INSTANCE));
        assertThrows(IllegalArgumentException.class, () -> RecoveringLeasedIdGenerator.create(
                lease, generatorFor(lease), scheduler, scheduler,
                100L, -1L, 100L, // negative jitter
                () -> lease, RecoveringLeasedIdGeneratorJavaTest::generatorFor, NoopLeaseRecoveryMetrics.INSTANCE));
        assertThrows(IllegalArgumentException.class, () -> RecoveringLeasedIdGenerator.create(
                lease, generatorFor(lease), scheduler, scheduler,
                0L, 0L, 100L, // non-positive base delay
                () -> lease, RecoveringLeasedIdGeneratorJavaTest::generatorFor, NoopLeaseRecoveryMetrics.INSTANCE));
    }

    @Test
    void shortFactoryOverloadsStillWork() {
        ScheduledExecutorService scheduler = executor("java-short");
        TestLease lost = new TestLease(1, false);
        TestLease replacement = new TestLease(2, true);
        RecoveringLeasedIdGenerator<Integer> generator = track(RecoveringLeasedIdGenerator.create(
                lost, generatorFor(lost), scheduler, 10L,
                () -> replacement, RecoveringLeasedIdGeneratorJavaTest::generatorFor));
        eventually(() -> generator.getCurrentLease() == replacement);
        assertSame(replacement, generator.getCurrentLease());
    }

    private static IdGenerator<Integer> generatorFor(WorkerIdLease lease) {
        return lease::getWorkerId;
    }

    private ScheduledExecutorService executor(String threadName) {
        ScheduledExecutorService executor = Executors.newSingleThreadScheduledExecutor(
                runnable -> new Thread(runnable, threadName));
        executors.add(executor);
        return executor;
    }

    private <G extends AutoCloseable> G track(G generator) {
        generators.add(generator);
        return generator;
    }

    private static void eventually(BooleanSupplier condition) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) return;
            try {
                Thread.sleep(5);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AssertionError(e);
            }
        }
        assertTrue(condition.getAsBoolean(), "condition was not met before timeout");
    }

    private static final class TestLease implements WorkerIdLease {
        private final int workerId;
        private volatile boolean valid;

        TestLease(int workerId, boolean valid) {
            this.workerId = workerId;
            this.valid = valid;
        }

        @Override public int getWorkerId() { return workerId; }
        @Override public int getDatacenterId() { return 0; }
        @Override public long getFencingToken() { return 0L; }
        @Override public boolean isValid() { return valid; }
        @Override public Long getRemainingTtlMillis() { return null; }
        @Override public void close() { valid = false; }
    }
}
