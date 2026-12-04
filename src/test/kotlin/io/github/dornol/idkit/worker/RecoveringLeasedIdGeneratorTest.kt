package io.github.dornol.idkit.worker

import io.github.dornol.idkit.IdGenerator
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.util.concurrent.Executors
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class RecoveringLeasedIdGeneratorTest {
    @Test
    fun `does not leak a replacement lease when closed during recovery`() {
        val scheduler = Executors.newSingleThreadScheduledExecutor()
        val first = TestLease(1)
        val replacement = TestLease(2)
        val acquisitionStarted = CountDownLatch(1)
        val continueAcquisition = CountDownLatch(1)
        val generator = RecoveringLeasedIdGenerator(
            initialLease = first,
            initialGenerator = generatorFor(first),
            scheduler = scheduler,
            recoveryRetryDelayMillis = 20,
            acquire = {
                acquisitionStarted.countDown()
                continueAcquisition.await(2, TimeUnit.SECONDS)
                replacement
            },
            generatorFactory = ::generatorFor,
        )

        try {
            first.valid = false
            assertTrue(acquisitionStarted.await(2, TimeUnit.SECONDS))
            generator.close()
            continueAcquisition.countDown()
            eventually { !replacement.valid }
            assertThrows<IllegalStateException> { generator.nextId() }
        } finally {
            continueAcquisition.countDown()
            generator.close()
            scheduler.shutdownNow()
        }
    }

    @Test
    fun `fails closed during lease loss and resumes after reacquisition`() {
        val scheduler = Executors.newSingleThreadScheduledExecutor()
        val first = TestLease(1)
        val replacement = TestLease(2)
        val recoveryAttempts = AtomicInteger()
        val recoverySuccesses = AtomicInteger()
        val generator = RecoveringLeasedIdGenerator(
            initialLease = first,
            initialGenerator = generatorFor(first),
            scheduler = scheduler,
            recoveryRetryDelayMillis = 20,
            acquire = { replacement },
            generatorFactory = ::generatorFor,
            metrics = object : LeaseRecoveryMetrics {
                override fun recoveryAttempted() { recoveryAttempts.incrementAndGet() }
                override fun recoverySucceeded() { recoverySuccesses.incrementAndGet() }
                override fun recoveryFailed() = Unit
                override fun recoveryActive(active: Boolean) = Unit
            },
        )

        try {
            assertEquals(1, generator.nextId())
            first.valid = false
            assertThrows<IllegalStateException> { generator.nextId() }
            eventually { generator.currentLease === replacement }
            assertEquals(2, generator.nextId())
            assertEquals(1, recoveryAttempts.get())
            assertEquals(1, recoverySuccesses.get())
        } finally {
            generator.close()
            scheduler.shutdownNow()
        }
    }

    @Test
    fun `keeps retrying after acquisition failure`() {
        val scheduler = Executors.newSingleThreadScheduledExecutor()
        val first = TestLease(1)
        val replacement = TestLease(2)
        val attempts = AtomicInteger()
        val generator = RecoveringLeasedIdGenerator(
            initialLease = first,
            initialGenerator = generatorFor(first),
            scheduler = scheduler,
            recoveryRetryDelayMillis = 20,
            acquire = {
                if (attempts.incrementAndGet() == 1) error("backend unavailable")
                replacement
            },
            generatorFactory = ::generatorFor,
        )

        try {
            first.valid = false
            eventually { generator.currentLease === replacement }
            assertEquals(2, generator.nextId())
            assertEquals(null, generator.lastRecoveryFailure)
        } finally {
            generator.close()
            scheduler.shutdownNow()
        }
    }

    @Test
    fun `recovers after a prolonged backend outage with bounded backoff`() {
        val scheduler = Executors.newSingleThreadScheduledExecutor()
        val first = TestLease(1)
        val replacement = TestLease(2)
        val attempts = AtomicInteger()
        val generator = RecoveringLeasedIdGenerator(
            initialLease = first,
            initialGenerator = generatorFor(first),
            scheduler = scheduler,
            recoveryRetryDelayMillis = 10,
            recoveryRetryJitterMillis = 0,
            recoveryMaxRetryDelayMillis = 40,
            acquire = {
                if (attempts.incrementAndGet() <= 3) error("simulated backend outage")
                replacement
            },
            generatorFactory = ::generatorFor,
        )

        try {
            first.valid = false
            eventually(timeoutMillis = 2_000) { generator.currentLease === replacement }
            assertEquals(4, attempts.get())
            assertEquals(2, generator.nextId())
        } finally {
            generator.close()
            scheduler.shutdownNow()
        }
    }

    @Test
    fun `failure to release the old lease does not close the replacement`() {
        val scheduler = Executors.newSingleThreadScheduledExecutor()
        val first = TestLease(1, throwOnClose = true)
        val replacement = TestLease(2)
        val generator = RecoveringLeasedIdGenerator(
            initialLease = first,
            initialGenerator = generatorFor(first),
            scheduler = scheduler,
            recoveryRetryDelayMillis = 20,
            acquire = { replacement },
            generatorFactory = ::generatorFor,
        )

        try {
            first.valid = false
            eventually { generator.currentLease === replacement }
            assertTrue(replacement.valid, "the freshly installed lease must stay open")
            assertEquals(0, replacement.closeCalls.get())
            assertEquals(2, generator.nextId())
            assertEquals(null, generator.lastRecoveryFailure)
            assertEquals(0L, generator.recoveryFailures)
        } finally {
            generator.close()
            scheduler.shutdownNow()
        }
    }

    @Test
    fun `throwing metrics callbacks do not disable recovery`() {
        val scheduler = Executors.newSingleThreadScheduledExecutor()
        val first = TestLease(1)
        val replacement = TestLease(2)
        val generator = RecoveringLeasedIdGenerator(
            initialLease = first,
            initialGenerator = generatorFor(first),
            scheduler = scheduler,
            recoveryRetryDelayMillis = 20,
            acquire = { replacement },
            generatorFactory = ::generatorFor,
            metrics = object : LeaseRecoveryMetrics {
                override fun recoveryAttempted() = error("metrics backend down")
                override fun recoverySucceeded() = error("metrics backend down")
                override fun recoveryFailed() = error("metrics backend down")
                override fun recoveryActive(active: Boolean) = error("metrics backend down")
            },
        )

        try {
            first.valid = false
            eventually { generator.currentLease === replacement }
            assertEquals(2, generator.nextId())
            assertTrue(!generator.isRecovering, "recovering flag must be reset after a tick")
        } finally {
            generator.close()
            scheduler.shutdownNow()
        }
    }

    @Test
    fun `recovery keeps running after a tick where metrics fail during cleanup`() {
        val scheduler = Executors.newSingleThreadScheduledExecutor()
        val first = TestLease(1)
        val second = TestLease(2)
        val third = TestLease(3)
        val leases = java.util.ArrayDeque(listOf(second, third))
        val generator = RecoveringLeasedIdGenerator(
            initialLease = first,
            initialGenerator = generatorFor(first),
            scheduler = scheduler,
            recoveryRetryDelayMillis = 20,
            acquire = { leases.removeFirst() },
            generatorFactory = ::generatorFor,
            metrics = object : LeaseRecoveryMetrics {
                override fun recoveryAttempted() = Unit
                override fun recoverySucceeded() = Unit
                override fun recoveryFailed() = Unit
                override fun recoveryActive(active: Boolean) { if (!active) error("gauge update failed") }
            },
        )

        try {
            first.valid = false
            eventually { generator.currentLease === second }
            // A second loss must still be noticed: the schedule chain survived the failing tick.
            second.valid = false
            eventually { generator.currentLease === third }
            assertEquals(3, generator.nextId())
        } finally {
            generator.close()
            scheduler.shutdownNow()
        }
    }

    // --- generator reuse for the same worker identity ------------------------------------------

    /** Emits 0, 1, 2, … so a reset (a freshly built generator) is directly observable. */
    private class CountingGenerator : IdGenerator<Long> {
        private val next = java.util.concurrent.atomic.AtomicLong()
        override fun nextId(): Long = next.getAndIncrement()
    }

    @Test
    fun `reacquiring the same identity keeps the existing generator and skips the factory`() {
        val scheduler = Executors.newSingleThreadScheduledExecutor()
        val first = TestLease(workerId = 3, datacenterId = 1)
        val sameIdentity = TestLease(workerId = 3, datacenterId = 1)
        val initialGenerator = CountingGenerator()
        val factoryCalls = AtomicInteger()
        val generator = RecoveringLeasedIdGenerator<Long>(
            initialLease = first,
            initialGenerator = initialGenerator,
            scheduler = scheduler,
            recoveryRetryDelayMillis = 20,
            acquire = { sameIdentity },
            generatorFactory = { factoryCalls.incrementAndGet(); CountingGenerator() },
        )

        try {
            assertEquals(listOf(0L, 1L, 2L), generator.nextIds(3))
            first.valid = false
            eventually { generator.currentLease === sameIdentity }

            assertEquals(0, factoryCalls.get(), "factory must not be called for the same identity")
            assertEquals(listOf(3L, 4L), generator.nextIds(2), "the sequence must continue, not restart")
            assertEquals(0, sameIdentity.closeCalls.get(), "the new lease must stay open")
            assertEquals(1, first.closeCalls.get(), "the lost lease is still released")
        } finally {
            generator.close()
            scheduler.shutdownNow()
        }
    }

    @Test
    fun `a different worker id builds a new generator through the factory`() {
        val scheduler = Executors.newSingleThreadScheduledExecutor()
        val first = TestLease(workerId = 3, datacenterId = 1)
        val otherWorker = TestLease(workerId = 4, datacenterId = 1)
        val factoryCalls = AtomicInteger()
        val generator = RecoveringLeasedIdGenerator<Long>(
            initialLease = first,
            initialGenerator = CountingGenerator(),
            scheduler = scheduler,
            recoveryRetryDelayMillis = 20,
            acquire = { otherWorker },
            generatorFactory = { factoryCalls.incrementAndGet(); CountingGenerator() },
        )

        try {
            generator.nextIds(3)
            first.valid = false
            eventually { generator.currentLease === otherWorker }

            assertEquals(1, factoryCalls.get())
            assertEquals(0L, generator.nextId(), "a new identity gets its own fresh generator")
        } finally {
            generator.close()
            scheduler.shutdownNow()
        }
    }

    @Test
    fun `the same worker id in another datacenter is a different identity`() {
        val scheduler = Executors.newSingleThreadScheduledExecutor()
        val first = TestLease(workerId = 3, datacenterId = 1)
        val otherDatacenter = TestLease(workerId = 3, datacenterId = 2)
        val factoryCalls = AtomicInteger()
        val generator = RecoveringLeasedIdGenerator<Long>(
            initialLease = first,
            initialGenerator = CountingGenerator(),
            scheduler = scheduler,
            recoveryRetryDelayMillis = 20,
            acquire = { otherDatacenter },
            generatorFactory = { factoryCalls.incrementAndGet(); CountingGenerator() },
        )

        try {
            generator.nextIds(3)
            first.valid = false
            eventually { generator.currentLease === otherDatacenter }

            assertEquals(1, factoryCalls.get())
            assertEquals(0L, generator.nextId())
        } finally {
            generator.close()
            scheduler.shutdownNow()
        }
    }

    @Test
    fun `recovering the same identity never re-emits ids from a borrowed time window`() {
        // Frozen clock + 3 sequence bits (8 ids per ms): every 8 ids the generator borrows the
        // next millisecond, so after 32 ids it runs 3 ms ahead of the wall clock (within the
        // default 10 ms tolerance). A generator rebuilt at that point would restart at the wall
        // clock and re-emit those exact ids under the same worker id.
        val clock = io.github.dornol.idkit.testing.TestClock()
        fun flakeFor(lease: WorkerIdLease) = io.github.dornol.idkit.flake.FlakeIdGenerator(
            timestampBits = 50,
            datacenterIdBits = 5,
            workerIdBits = 5,
            datacenterId = lease.datacenterId,
            workerId = lease.workerId,
            clock = clock,
        )
        val scheduler = Executors.newSingleThreadScheduledExecutor()
        val first = TestLease(workerId = 5)
        val sameIdentity = TestLease(workerId = 5)
        val generator = RecoveringLeasedIdGenerator(
            initialLease = first,
            initialGenerator = flakeFor(first),
            scheduler = scheduler,
            recoveryRetryDelayMillis = 20,
            acquire = { sameIdentity },
            generatorFactory = ::flakeFor,
        )

        try {
            val before = generator.nextIds(32)
            first.valid = false
            eventually { generator.currentLease === sameIdentity }
            val after = generator.nextIds(32)

            val all = before + after
            assertEquals(all.size, all.toSet().size, "ids must be unique across recovery")
            for (i in 1 until all.size) {
                assertTrue(all[i] > all[i - 1], "ids must strictly increase across recovery at i=$i")
            }
        } finally {
            generator.close()
            scheduler.shutdownNow()
        }
    }

    @Test
    fun `returning to an earlier identity via another one reuses its original generator`() {
        val scheduler = Executors.newSingleThreadScheduledExecutor()
        val workerA = TestLease(workerId = 3)
        val workerB = TestLease(workerId = 4)
        val workerAAgain = TestLease(workerId = 3)
        val leases = java.util.ArrayDeque(listOf<WorkerIdLease>(workerB, workerAAgain))
        val factoryCalls = java.util.concurrent.CopyOnWriteArrayList<Int>()
        val generator = RecoveringLeasedIdGenerator<Long>(
            initialLease = workerA,
            initialGenerator = CountingGenerator(),
            scheduler = scheduler,
            recoveryRetryDelayMillis = 20,
            acquire = { leases.removeFirst() },
            generatorFactory = { lease -> factoryCalls += lease.workerId; CountingGenerator() },
        )

        try {
            assertEquals(listOf(0L, 1L, 2L), generator.nextIds(3)) // A's generator
            workerA.valid = false
            eventually { generator.currentLease === workerB }
            assertEquals(listOf(0L, 1L), generator.nextIds(2)) // B's fresh generator
            workerB.valid = false
            eventually { generator.currentLease === workerAAgain }

            assertEquals(listOf(4), factoryCalls, "the factory runs once per identity (only for B)")
            assertEquals(listOf(3L, 4L), generator.nextIds(2), "A continues where it stopped")
        } finally {
            generator.close()
            scheduler.shutdownNow()
        }
    }

    @Test
    fun `A to B to A recovery never re-emits ids from A's borrowed time window`() {
        val clock = io.github.dornol.idkit.testing.TestClock()
        fun flakeFor(lease: WorkerIdLease) = io.github.dornol.idkit.flake.FlakeIdGenerator(
            timestampBits = 50,
            datacenterIdBits = 5,
            workerIdBits = 5,
            datacenterId = lease.datacenterId,
            workerId = lease.workerId,
            clock = clock,
        )
        val scheduler = Executors.newSingleThreadScheduledExecutor()
        val workerA = TestLease(workerId = 5)
        val workerB = TestLease(workerId = 6)
        val workerAAgain = TestLease(workerId = 5)
        val leases = java.util.ArrayDeque(listOf<WorkerIdLease>(workerB, workerAAgain))
        val generator = RecoveringLeasedIdGenerator(
            initialLease = workerA,
            initialGenerator = flakeFor(workerA),
            scheduler = scheduler,
            recoveryRetryDelayMillis = 20,
            acquire = { leases.removeFirst() },
            generatorFactory = ::flakeFor,
        )

        try {
            val fromA = generator.nextIds(32) // frozen clock: A runs 3 ms ahead
            workerA.valid = false
            eventually { generator.currentLease === workerB }
            generator.nextIds(8)
            workerB.valid = false
            eventually { generator.currentLease === workerAAgain }
            val fromAAgain = generator.nextIds(32)

            val all = fromA + fromAAgain
            assertEquals(all.size, all.toSet().size, "worker 5 must never repeat an id")
            for (i in 1 until all.size) assertTrue(all[i] > all[i - 1], "worker 5 ids must keep increasing at i=$i")
        } finally {
            generator.close()
            scheduler.shutdownNow()
        }
    }

    @Test
    fun `a failing factory is not cached and is retried on the next recovery`() {
        val scheduler = Executors.newSingleThreadScheduledExecutor()
        val first = TestLease(workerId = 1)
        val attempts = AtomicInteger()
        val factoryCalls = AtomicInteger()
        val generator = RecoveringLeasedIdGenerator<Long>(
            initialLease = first,
            initialGenerator = CountingGenerator(),
            scheduler = scheduler,
            recoveryRetryDelayMillis = 20,
            acquire = { attempts.incrementAndGet(); TestLease(workerId = 2) },
            generatorFactory = {
                if (factoryCalls.incrementAndGet() == 1) error("factory failed once")
                CountingGenerator()
            },
        )

        try {
            first.valid = false
            eventually { generator.currentLease.workerId == 2 }
            assertEquals(2, factoryCalls.get(), "the failed build is retried, not served from the cache")
            assertEquals(0L, generator.nextId())
            assertEquals(1L, generator.recoveryFailures)
        } finally {
            generator.close()
            scheduler.shutdownNow()
        }
    }

    @Test
    fun `close cancels the pending recovery tick so nothing runs afterwards`() {
        val scheduler = java.util.concurrent.ScheduledThreadPoolExecutor(1).apply { removeOnCancelPolicy = true }
        val lease = TestLease(1)
        val acquisitions = AtomicInteger()
        val generator = RecoveringLeasedIdGenerator(
            initialLease = lease,
            initialGenerator = generatorFor(lease),
            scheduler = scheduler,
            recoveryRetryDelayMillis = 30,
            acquire = { acquisitions.incrementAndGet(); TestLease(2) },
            generatorFactory = ::generatorFor,
        )
        try {
            assertEquals(1, scheduler.queue.size, "construction schedules the first recovery tick")
            generator.close()
            generator.close()

            assertTrue(scheduler.queue.isEmpty(), "close must cancel the scheduled tick")
            assertEquals(1, lease.closeCalls.get(), "the lease is released once")
            lease.valid = false
            Thread.sleep(150)
            assertEquals(0, acquisitions.get(), "no recovery may run after close")
        } finally {
            scheduler.shutdownNow()
        }
    }

    @Test
    fun `a tick that is already running does not re-arm recovery after close`() {
        val scheduler = java.util.concurrent.ScheduledThreadPoolExecutor(1).apply { removeOnCancelPolicy = true }
        val lease = TestLease(1)
        val acquiring = CountDownLatch(1)
        val release = CountDownLatch(1)
        val acquisitions = AtomicInteger()
        val generator = RecoveringLeasedIdGenerator(
            initialLease = lease,
            initialGenerator = generatorFor(lease),
            scheduler = scheduler,
            recoveryRetryDelayMillis = 20,
            acquire = {
                acquisitions.incrementAndGet()
                acquiring.countDown()
                release.await(2, TimeUnit.SECONDS)
                error("backend down")
            },
            generatorFactory = ::generatorFor,
        )
        try {
            lease.valid = false
            assertTrue(acquiring.await(2, TimeUnit.SECONDS))
            generator.close()
            release.countDown()
            Thread.sleep(150)
            assertTrue(scheduler.queue.isEmpty(), "the finished tick must not schedule another one")
            assertEquals(1, acquisitions.get())
        } finally {
            release.countDown()
            scheduler.shutdownNow()
        }
    }

    private fun generatorFor(lease: WorkerIdLease): IdGenerator<Int> = object : IdGenerator<Int> {
        override fun nextId(): Int = lease.workerId
    }

    private fun eventually(timeoutMillis: Long = 2_000, condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis)
        while (System.nanoTime() < deadline) {
            if (condition()) return
            Thread.sleep(10)
        }
        assertTrue(condition(), "condition was not met before timeout")
    }

    private class TestLease(
        override val workerId: Int,
        private val throwOnClose: Boolean = false,
        override val datacenterId: Int = 0,
    ) : WorkerIdLease {
        @Volatile var valid: Boolean = true
        val closeCalls = AtomicInteger()
        override val isValid: Boolean get() = valid
        override fun close() {
            closeCalls.incrementAndGet()
            valid = false
            if (throwOnClose) error("simulated release failure")
        }
    }
}
