package io.github.dornol.idkit.r2dbc

import io.r2dbc.spi.Connection
import io.r2dbc.spi.ConnectionFactory
import io.r2dbc.spi.ConnectionFactoryMetadata
import io.r2dbc.spi.R2dbcNonTransientResourceException
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.reactivestreams.Publisher
import reactor.core.publisher.Mono
import java.time.Duration
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** Argument checks and retry behavior of [R2dbcWorkerIdLeaseStore]; no database involved. */
class R2dbcArgumentTest {

    private val opened = AtomicInteger()
    private val scheduler = Executors.newSingleThreadScheduledExecutor()

    /** Counts connection attempts and fails each one like an unreachable database. */
    private val unreachable = object : ConnectionFactory {
        override fun create(): Publisher<out Connection> = Mono.defer {
            opened.incrementAndGet()
            Mono.error(R2dbcNonTransientResourceException("connection refused"))
        }
        override fun getMetadata(): ConnectionFactoryMetadata = ConnectionFactoryMetadata { "unreachable" }
    }

    @AfterEach
    fun stopScheduler() {
        scheduler.shutdownNow()
    }

    private fun store() = R2dbcWorkerIdLeaseStore(unreachable, scheduler)

    @Test
    fun `the constructor rejects unsafe table names and invalid settings`() {
        for (table in listOf("bad name", "x; DROP TABLE y", "1table", "")) {
            assertThrows<IllegalArgumentException> { R2dbcWorkerIdLeaseStore(unreachable, scheduler, tableName = table) }
        }
        assertThrows<IllegalArgumentException> { R2dbcWorkerIdLeaseStore(unreachable, scheduler, clockSkewAllowanceMillis = -1) }
        for (timeout in listOf(Duration.ZERO, Duration.ofMillis(-1))) {
            assertThrows<IllegalArgumentException> { R2dbcWorkerIdLeaseStore(unreachable, scheduler, operationTimeout = timeout) }
        }
        for (interval in listOf(0L, -1L)) {
            assertThrows<IllegalArgumentException> { R2dbcWorkerIdLeaseStore(unreachable, scheduler, heartbeatIntervalMillis = interval) }
        }
        assertEquals(0, opened.get())
    }

    @Test
    fun `store methods reject invalid arguments before connecting`() {
        val store = store()
        val calls = listOf<Pair<String, () -> Unit>>(
            "workerCount must be > 0" to { store.validateSchema(0) },
            "datacenterId must be >= 0" to { store.validateSchema(1, -1) },
            "workerCount must be > 0" to { store.migrationSql(0) },
            "datacenterId must be >= 0" to { store.migrationSql(1, -1) },
            "workerCount must be > 0" to { store.initialize(0) },
            "datacenterId must be >= 0" to { store.initialize(1, -1) },
            "workerId must be >= 0" to { store.inspect(-1, 0) },
            "datacenterId must be >= 0" to { store.inspect(0, -1) },
            "workerId must be >= 0" to { store.tryAcquire(-1, 0, "o", 1_000) },
            "datacenterId must be >= 0" to { store.tryAcquire(0, -1, "o", 1_000) },
            "owner must not be blank" to { store.tryAcquire(0, 0, " ", 1_000) },
            "ttlMillis must be > 0" to { store.tryAcquire(0, 0, "o", 0) },
            "workerCount must be > 0" to { store.acquireAny(0, owner = "o") },
            "acquisitionAttempts must be > 0" to { store.acquireAny(1, owner = "o", acquisitionAttempts = 0) },
            "acquisitionRetryDelayMillis must be >= 0" to { store.acquireAny(1, owner = "o", acquisitionRetryDelayMillis = -1) },
        )
        for ((message, call) in calls) {
            assertEquals(message, assertThrows<IllegalArgumentException> { call() }.message)
        }
        assertEquals(0, opened.get())
    }

    @Test
    fun `acquisition against an unreachable database retries and reports the last failure`() {
        val ex = assertThrows<IllegalStateException> {
            store().acquireAny(2, owner = "o", acquisitionAttempts = 3, acquisitionRetryDelayMillis = 1)
        }
        assertTrue(ex.message!!.startsWith("No worker identity is available or the lease backend did not recover"), ex.message)
        assertTrue(ex.cause != null, "the backend failure is kept as the cause")
        assertEquals(3, opened.get(), "one connection attempt per acquisition attempt")
    }

    @Test
    fun `an interrupt during the acquisition retry delay stops and keeps the interrupt flag`() {
        Thread.currentThread().interrupt()
        try {
            val started = System.nanoTime()
            val ex = assertThrows<IllegalStateException> {
                store().acquireAny(1, owner = "o", acquisitionAttempts = 3, acquisitionRetryDelayMillis = 10_000, initializeSchema = false)
            }
            assertEquals("Interrupted while retrying R2DBC worker lease acquisition", ex.message)
            assertTrue(ex.cause is InterruptedException)
            assertTrue(Thread.currentThread().isInterrupted)
            assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started) < 5_000)
            assertEquals(1, opened.get(), "the first attempt ran, the delay was cut short")
        } finally {
            Thread.interrupted()
        }
    }

    @Test
    fun `a closed store rejects further use`() {
        val store = store()
        store.close()
        for (call in listOf<() -> Unit>(
            { store.tryAcquire(0, 0, "o", 1_000) },
            { store.acquireAny(1, owner = "o") },
        )) {
            assertThrows<IllegalStateException> { call() }
        }
        assertEquals(0, opened.get())
    }
}
