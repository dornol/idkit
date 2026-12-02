package io.github.dornol.idkit.worker

import io.github.dornol.idkit.IdGenerator
import org.slf4j.LoggerFactory
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.ThreadLocalRandom
import java.util.function.Function
import java.util.function.Supplier

/**
 * Reacquires a worker lease after it expires and atomically swaps to a generator built for the
 * new worker identity. Calls fail closed while no valid lease is available.
 *
 * When the reacquired lease carries the **same** `(workerId, datacenterId)` as the lost one, the
 * existing generator instance is kept and [generatorFactory] is not called. A fresh generator
 * would forget the last timestamp it emitted: if the old one was running ahead of the wall clock
 * (a borrowed slice, or an absorbed clock regression), the new one could re-emit ids from that
 * window under the same worker id. Reusing the instance preserves monotonicity across recovery.
 */
class RecoveringLeasedIdGenerator<T>(
    initialLease: WorkerIdLease,
    initialGenerator: IdGenerator<T>,
    private val scheduler: ScheduledExecutorService,
    private val recoveryScheduler: ScheduledExecutorService = scheduler,
    private val recoveryRetryDelayMillis: Long = 1_000L,
    private val recoveryRetryJitterMillis: Long = 0L,
    private val recoveryMaxRetryDelayMillis: Long = recoveryRetryDelayMillis,
    private val acquire: () -> WorkerIdLease,
    private val generatorFactory: (WorkerIdLease) -> IdGenerator<T>,
    private val metrics: LeaseRecoveryMetrics = NoopLeaseRecoveryMetrics,
) : IdGenerator<T>, LeaseRecoveryStatus, AutoCloseable {
    companion object {
        /** Java-friendly factory for configuring automatic lease recovery. */
        @JvmStatic
        @JvmOverloads
        fun <T> create(
            initialLease: WorkerIdLease,
            initialGenerator: IdGenerator<T>,
            scheduler: ScheduledExecutorService,
            recoveryRetryDelayMillis: Long,
            acquire: Supplier<WorkerIdLease>,
            generatorFactory: Function<WorkerIdLease, IdGenerator<T>>,
            metrics: LeaseRecoveryMetrics = NoopLeaseRecoveryMetrics,
        ): RecoveringLeasedIdGenerator<T> = RecoveringLeasedIdGenerator(
            initialLease = initialLease,
            initialGenerator = initialGenerator,
            scheduler = scheduler,
            recoveryRetryDelayMillis = recoveryRetryDelayMillis,
            acquire = acquire::get,
            generatorFactory = generatorFactory::apply,
            metrics = metrics,
        )

        /**
         * Java-friendly factory exposing every recovery option.
         *
         * @param recoveryScheduler executor that runs recovery attempts; pass [scheduler] to share it.
         * @param recoveryRetryJitterMillis random `0..jitter` ms added to each attempt's delay so a
         *   fleet that lost its leases together does not retry in lockstep; `0` disables it.
         * @param recoveryMaxRetryDelayMillis cap for the exponential backoff applied after
         *   consecutive failures; must be `>= recoveryRetryDelayMillis` (equal disables backoff).
         * @since 4.0.0
         */
        @JvmStatic
        fun <T> create(
            initialLease: WorkerIdLease,
            initialGenerator: IdGenerator<T>,
            scheduler: ScheduledExecutorService,
            recoveryScheduler: ScheduledExecutorService,
            recoveryRetryDelayMillis: Long,
            recoveryRetryJitterMillis: Long,
            recoveryMaxRetryDelayMillis: Long,
            acquire: Supplier<WorkerIdLease>,
            generatorFactory: Function<WorkerIdLease, IdGenerator<T>>,
            metrics: LeaseRecoveryMetrics,
        ): RecoveringLeasedIdGenerator<T> = RecoveringLeasedIdGenerator(
            initialLease = initialLease,
            initialGenerator = initialGenerator,
            scheduler = scheduler,
            recoveryScheduler = recoveryScheduler,
            recoveryRetryDelayMillis = recoveryRetryDelayMillis,
            recoveryRetryJitterMillis = recoveryRetryJitterMillis,
            recoveryMaxRetryDelayMillis = recoveryMaxRetryDelayMillis,
            acquire = acquire::get,
            generatorFactory = generatorFactory::apply,
            metrics = metrics,
        )
    }

    private val log = LoggerFactory.getLogger(RecoveringLeasedIdGenerator::class.java)
    private val closed = AtomicBoolean(false)
    private val recovering = AtomicBoolean(false)
    private val state = AtomicReference(State(initialGenerator, LeasedIdGenerator(initialGenerator, initialLease)))
    private val lastFailure = AtomicReference<Throwable?>(null)
    private val attempts = AtomicLong()
    private val failures = AtomicLong()
    private var recovery: ScheduledFuture<*> = NoopScheduledFuture
    private val lifecycleLock = Any()
    private val consecutiveRecoveryFailures = AtomicLong()

    init {
        require(recoveryRetryDelayMillis > 0) { "recoveryRetryDelayMillis must be > 0" }
        require(recoveryRetryJitterMillis >= 0) { "recoveryRetryJitterMillis must be >= 0" }
        require(recoveryMaxRetryDelayMillis >= recoveryRetryDelayMillis) {
            "recoveryMaxRetryDelayMillis must be >= recoveryRetryDelayMillis"
        }
        recovery = scheduleRecovery(recoveryRetryDelayMillis)
    }

    override val currentLease: WorkerIdLease
        get() = state.get().generator.lease

    override val isRecovering: Boolean
        get() = recovering.get()

    override val lastRecoveryFailure: Throwable?
        get() = lastFailure.get()

    override val recoveryAttempts: Long
        get() = attempts.get()

    override val recoveryFailures: Long
        get() = failures.get()

    override fun nextId(): T {
        check(!closed.get()) { "Recovering ID generator is already closed" }
        val current = state.get()
        check(current.generator.lease.isValid) {
            "Worker identity lease is unavailable; ID generation is temporarily paused"
        }
        return current.generator.nextId()
    }

    override fun nextIds(count: Int): List<T> {
        require(count >= 0) { "count must be >= 0, but was $count" }
        if (count == 0) return emptyList()
        return List(count) { nextId() }
    }

    private fun recoverIfNeeded(): Boolean {
        if (closed.get()) return true
        val current = state.get()
        if (current.generator.lease.isValid || !recovering.compareAndSet(false, true)) return true
        // Everything after the CAS sits inside try/finally so `recovering` is always reset —
        // otherwise a throwing metrics sink would disable recovery for the rest of the process.
        try {
            attempts.incrementAndGet()
            safeMetric { metrics.recoveryAttempted() }
            safeMetric { metrics.recoveryActive(true) }

            val newLease = acquire()
            val replacement = try {
                // Only this thread swaps `state` (guarded by `recovering`), so `current` is still
                // the state being replaced.
                val delegate = if (sameIdentity(current.generator.lease, newLease)) {
                    current.delegate
                } else {
                    generatorFactory(newLease)
                }
                State(delegate, LeasedIdGenerator(delegate, newLease))
            } catch (failure: Exception) {
                closeQuietly(newLease, failure)
                throw failure
            }

            val previous = synchronized(lifecycleLock) {
                if (closed.get()) {
                    closeQuietly(newLease, null)
                    return true
                }
                lastFailure.set(null)
                consecutiveRecoveryFailures.set(0)
                state.getAndSet(replacement)
            }
            // The swap is committed. Releasing the old (already invalid) lease is best-effort
            // and must never touch the freshly installed one, even if the backend call fails.
            closeQuietly(previous.generator.lease, null)
            safeMetric { metrics.recoverySucceeded() }
        } catch (failure: Exception) {
            failures.incrementAndGet()
            lastFailure.set(failure)
            consecutiveRecoveryFailures.incrementAndGet()
            safeMetric { metrics.recoveryFailed() }
        } finally {
            recovering.set(false)
            safeMetric { metrics.recoveryActive(false) }
        }
        return consecutiveRecoveryFailures.get() == 0L
    }

    private inline fun safeMetric(block: () -> Unit) {
        try {
            block()
        } catch (failure: Exception) {
            log.warn("Lease recovery metrics callback failed; ignoring", failure)
        }
    }

    private fun closeQuietly(lease: WorkerIdLease, primary: Exception?) {
        try {
            lease.close()
        } catch (failure: Exception) {
            if (primary != null) primary.addSuppressed(failure)
            else log.warn("Failed to release worker lease (workerId={})", lease.workerId, failure)
        }
    }

    override fun close() {
        synchronized(lifecycleLock) {
            if (!closed.compareAndSet(false, true)) return
            recovery.cancel(false)
            state.get().generator.lease.close()
        }
    }

    private fun scheduleRecovery(baseDelayMillis: Long): ScheduledFuture<*> = synchronized(lifecycleLock) {
        if (closed.get()) return@synchronized NoopScheduledFuture
        recoveryScheduler.schedule(
            {
                // The chain re-arms itself from `finally`: an unexpected throwable escaping one
                // tick must not silently end recovery for the lifetime of the generator.
                var recovered = false
                try {
                    recovered = recoverIfNeeded()
                } finally {
                    if (!closed.get()) {
                        val nextDelay = if (recovered) recoveryRetryDelayMillis else backoffDelayMillis()
                        synchronized(lifecycleLock) {
                            if (!closed.get()) {
                                recovery = scheduleRecovery(nextDelay)
                            }
                        }
                    }
                }
            },
            jitteredDelay(baseDelayMillis),
            TimeUnit.MILLISECONDS,
        )
    }

    private fun backoffDelayMillis(): Long {
        val failures = consecutiveRecoveryFailures.get().coerceAtMost(62L)
        val multiplier = 1L shl (failures - 1).toInt().coerceAtLeast(0)
        return runCatching { Math.multiplyExact(recoveryRetryDelayMillis, multiplier) }
            .getOrDefault(recoveryMaxRetryDelayMillis)
            .coerceAtMost(recoveryMaxRetryDelayMillis)
    }

    private fun jitteredDelay(delayMillis: Long): Long {
        if (recoveryRetryJitterMillis == 0L) return delayMillis
        val jitter = ThreadLocalRandom.current().nextLong(recoveryRetryJitterMillis + 1)
        return (delayMillis + jitter).coerceAtMost(Long.MAX_VALUE)
    }

    private object NoopScheduledFuture : ScheduledFuture<Any?> {
        override fun getDelay(unit: TimeUnit): Long = 0
        override fun compareTo(other: java.util.concurrent.Delayed): Int = 0
        override fun cancel(mayInterruptIfRunning: Boolean): Boolean = false
        override fun isCancelled(): Boolean = false
        override fun isDone(): Boolean = true
        override fun get(): Any? = null
        override fun get(timeout: Long, unit: TimeUnit): Any? = null
    }

    private fun sameIdentity(previous: WorkerIdLease, next: WorkerIdLease): Boolean =
        previous.workerId == next.workerId && previous.datacenterId == next.datacenterId

    /** [delegate] is the unguarded generator, kept so it can be reused for the same identity. */
    private class State<T>(val delegate: IdGenerator<T>, val generator: LeasedIdGenerator<T>)
}
