package io.github.dornol.idkit.jdbc

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.lang.reflect.Proxy
import java.sql.SQLException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.sql.DataSource

/** Argument checks of the JDBC classes; they must fail before any connection is opened. */
class JdbcArgumentTest {

    private val opened = AtomicInteger()
    private val scheduler = Executors.newSingleThreadScheduledExecutor()

    /** Counts connection attempts and fails each one like an unreachable database. */
    private val unreachable = Proxy.newProxyInstance(DataSource::class.java.classLoader, arrayOf(DataSource::class.java)) { _, method, _ ->
        if (method.name == "getConnection") {
            opened.incrementAndGet()
            throw SQLException("connection refused", "08001")
        }
        throw UnsupportedOperationException(method.name)
    } as DataSource

    @AfterEach
    fun stopScheduler() {
        scheduler.shutdownNow()
    }

    private fun store() = JdbcWorkerIdLeaseStore(unreachable, scheduler)

    @Test
    fun `the store constructor rejects unsafe table names and invalid settings`() {
        for (table in listOf("bad name", "x; DROP TABLE y", "1table", "")) {
            assertEquals(
                "tableName must be a simple SQL identifier",
                assertThrows<IllegalArgumentException> { JdbcWorkerIdLeaseStore(unreachable, scheduler, tableName = table) }.message,
            )
        }
        assertEquals(
            "clockSkewAllowanceMillis must be >= 0",
            assertThrows<IllegalArgumentException> { JdbcWorkerIdLeaseStore(unreachable, scheduler, clockSkewAllowanceMillis = -1) }.message,
        )
        assertEquals(
            "statementTimeoutSeconds must be >= 0",
            assertThrows<IllegalArgumentException> { JdbcWorkerIdLeaseStore(unreachable, scheduler, statementTimeoutSeconds = -1) }.message,
        )
        for (interval in listOf(0L, -1L)) {
            assertEquals(
                "heartbeatIntervalMillis must be > 0 when specified",
                assertThrows<IllegalArgumentException> { JdbcWorkerIdLeaseStore(unreachable, scheduler, heartbeatIntervalMillis = interval) }.message,
            )
        }
        // The boundaries are accepted.
        JdbcWorkerIdLeaseStore(unreachable, scheduler, tableName = "_t1", clockSkewAllowanceMillis = 0, statementTimeoutSeconds = 0, heartbeatIntervalMillis = 1)
    }

    @Test
    fun `store methods reject invalid worker ranges before connecting`() {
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
    fun `a closed store rejects further use`() {
        val store = store()
        store.close()
        for (call in listOf<() -> Unit>(
            { store.tryAcquire(0, 0, "o", 1_000) },
            { store.acquireAny(1, owner = "o") },
            { store.initialize(1) },
            { store.validateSchema(1) },
        )) {
            assertThrows<IllegalStateException> { call() }
        }
        assertEquals(0, opened.get())
    }

    @Test
    fun `the fencing classes reject unsafe table names, blank resources, and non-positive tokens`() {
        for (table in listOf("bad name", "x; DROP TABLE y", "")) {
            assertThrows<IllegalArgumentException> { JdbcFencingTokenValidator(unreachable, tableName = table) }
            assertThrows<IllegalArgumentException> { JdbcFencedOperationExecutor(unreachable, tableName = table) }
        }
        val validator = JdbcFencingTokenValidator(unreachable)
        val executor = JdbcFencedOperationExecutor(unreachable)
        for (resource in listOf("", "  ")) {
            assertThrows<IllegalArgumentException> { validator.accept(resource, 1) }
            assertThrows<IllegalArgumentException> { validator.current(resource) }
            assertThrows<IllegalArgumentException> { executor.execute(resource, 1) {} }
            assertThrows<IllegalArgumentException> { executor.executeWithConnection(resource, 1) {} }
        }
        for (token in listOf(0L, -1L, Long.MIN_VALUE)) {
            assertThrows<IllegalArgumentException> { validator.accept("r", token) }
            assertThrows<IllegalArgumentException> { executor.execute("r", token) {} }
        }
        assertEquals(0, opened.get())
    }

    @Test
    fun `an interrupt during the acquisition retry delay stops and keeps the interrupt flag`() {
        Thread.currentThread().interrupt()
        try {
            val started = System.nanoTime()
            val ex = assertThrows<IllegalStateException> {
                store().acquireAny(1, owner = "o", acquisitionAttempts = 3, acquisitionRetryDelayMillis = 10_000, initializeSchema = false)
            }
            assertEquals("Interrupted while retrying JDBC worker lease acquisition", ex.message)
            assertTrue(Thread.currentThread().isInterrupted)
            assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started) < 5_000)
            assertEquals(1, opened.get(), "the first attempt ran, the delay was cut short")
        } finally {
            Thread.interrupted()
        }
    }
}
