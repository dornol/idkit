package io.github.dornol.idkit.spring.boot

import io.github.dornol.idkit.worker.WorkerIdLease
import org.junit.jupiter.api.Assertions.assertDoesNotThrow
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestFactory
import org.junit.jupiter.api.assertThrows
import java.sql.SQLException
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class IdKitAutoConfigurationSupportTest {

    // --- validation ----------------------------------------------------------------------------

    @Test
    fun `default properties are valid for every backend`() {
        val properties = IdKitProperties()
        assertDoesNotThrow {
            IdKitAutoConfigurationSupport.validateCommon(properties)
            IdKitAutoConfigurationSupport.validateJdbc(properties)
            IdKitAutoConfigurationSupport.validateR2dbc(properties)
        }
    }

    /** Each invalid setting, alone on top of the defaults, must be rejected with its own message. */
    @TestFactory
    fun `common validation rejects each invalid setting with a message naming it`(): List<DynamicTest> = listOf<Pair<String, IdKitProperties.() -> Unit>>(
        "idkit.worker-count must be > 0" to { workerCount = 0 },
        "idkit.worker-count must be > 0" to { workerCount = -1 },
        "idkit.worker-id must be between 0 and worker-count - 1" to { workerCount = 4; workerId = 4 },
        "idkit.worker-id must be between 0 and worker-count - 1" to { workerId = -1 },
        "idkit.datacenter-id must be >= 0" to { datacenterId = -1 },
        "idkit.owner must not be blank" to { owner = " " },
        "idkit.lease-ttl must be positive" to { leaseTtl = Duration.ZERO },
        "idkit.lease-ttl must be positive" to { leaseTtl = Duration.ofSeconds(-1) },
        "idkit.acquisition-attempts must be between 1 and 10" to { acquisitionAttempts = 0 },
        "idkit.acquisition-attempts must be between 1 and 10" to { acquisitionAttempts = 11 },
        "idkit.acquisition-retry-delay must not be negative" to { acquisitionRetryDelay = Duration.ofMillis(-1) },
        "idkit.recovery.retry-delay must be positive" to { recovery.retryDelay = Duration.ZERO },
        "idkit.recovery.retry-jitter must not be negative" to { recovery.retryJitter = Duration.ofMillis(-1) },
        "idkit.recovery.max-retry-delay must be positive" to { recovery.maxRetryDelay = Duration.ZERO },
        "idkit.recovery.max-retry-delay must be >= retry-delay" to {
            recovery.retryDelay = Duration.ofSeconds(5); recovery.maxRetryDelay = Duration.ofSeconds(4)
        },
        "idkit.heartbeat-interval must be positive" to { heartbeatInterval = Duration.ZERO },
        "idkit.heartbeat-interval must be positive" to { heartbeatInterval = Duration.ofSeconds(-1) },
        "idkit.heartbeat-interval must be shorter than idkit.lease-ttl" to {
            leaseTtl = Duration.ofSeconds(10); heartbeatInterval = Duration.ofSeconds(10)
        },
        "idkit.heartbeat-interval must be shorter than idkit.lease-ttl" to { heartbeatInterval = Duration.ofNanos(1) },
        "idkit.backend-operation-timeout must be positive" to { backendOperationTimeout = Duration.ZERO },
        "idkit.startup-jitter must not be negative" to { startupJitter = Duration.ofMillis(-1) },
        "idkit.lease-namespace must be a simple identifier" to { leaseNamespace = "invalid-name" },
        "idkit.lease-namespace must be a simple identifier" to { leaseNamespace = "1tenant" },
        "idkit.lease-namespace must be a simple identifier" to { leaseNamespace = "" },
    ).mapIndexed { index, (message, mutate) ->
        DynamicTest.dynamicTest("#$index $message") {
            val properties = IdKitProperties().apply(mutate)
            val ex = assertThrows<IllegalArgumentException> { IdKitAutoConfigurationSupport.validateCommon(properties) }
            assertEquals(message, ex.message)
        }
    }

    @Test
    fun `common validation accepts the boundary values`() {
        val properties = IdKitProperties().apply {
            workerCount = 4
            workerId = 3
            datacenterId = 0
            acquisitionAttempts = 10
            acquisitionRetryDelay = Duration.ZERO
            recovery.retryJitter = Duration.ZERO
            recovery.retryDelay = Duration.ofSeconds(2)
            recovery.maxRetryDelay = Duration.ofSeconds(2)
            leaseTtl = Duration.ofSeconds(10)
            heartbeatInterval = Duration.ofMillis(9_999)
            startupJitter = Duration.ZERO
            leaseNamespace = "_tenant_1"
        }
        assertDoesNotThrow { IdKitAutoConfigurationSupport.validateCommon(properties) }

        properties.acquisitionAttempts = 1
        properties.workerId = 0
        assertDoesNotThrow { IdKitAutoConfigurationSupport.validateCommon(properties) }
    }

    @Test
    fun `JDBC validation rejects a negative clock skew allowance and a blank DataSource bean name`() {
        val skew = IdKitProperties().apply { jdbc.clockSkewAllowance = Duration.ofMillis(-1) }
        assertEquals(
            "idkit.jdbc.clock-skew-allowance must not be negative",
            assertThrows<IllegalArgumentException> { IdKitAutoConfigurationSupport.validateJdbc(skew) }.message,
        )
        val blank = IdKitProperties().apply { jdbc.dataSourceBeanName = " " }
        assertEquals(
            "idkit.jdbc.data-source-bean-name must not be blank",
            assertThrows<IllegalArgumentException> { IdKitAutoConfigurationSupport.validateJdbc(blank) }.message,
        )
        val valid = IdKitProperties().apply { jdbc.clockSkewAllowance = Duration.ZERO; jdbc.dataSourceBeanName = "leases" }
        assertDoesNotThrow { IdKitAutoConfigurationSupport.validateJdbc(valid) }
    }

    @Test
    fun `R2DBC validation rejects a negative clock skew allowance and a blank ConnectionFactory bean name`() {
        val skew = IdKitProperties().apply { r2dbc.clockSkewAllowance = Duration.ofMillis(-1) }
        assertEquals(
            "idkit.r2dbc.clock-skew-allowance must not be negative",
            assertThrows<IllegalArgumentException> { IdKitAutoConfigurationSupport.validateR2dbc(skew) }.message,
        )
        val blank = IdKitProperties().apply { r2dbc.connectionFactoryBeanName = "" }
        assertEquals(
            "idkit.r2dbc.connection-factory-bean-name must not be blank",
            assertThrows<IllegalArgumentException> { IdKitAutoConfigurationSupport.validateR2dbc(blank) }.message,
        )
        val valid = IdKitProperties().apply { r2dbc.clockSkewAllowance = Duration.ZERO; r2dbc.connectionFactoryBeanName = "leases" }
        assertDoesNotThrow { IdKitAutoConfigurationSupport.validateR2dbc(valid) }
    }

    // --- acquisition ---------------------------------------------------------------------------

    @Test
    fun `configured acquisition retries and preserves the first available worker`() {
        val properties = IdKitProperties().apply {
            workerCount = 3
            acquisitionAttempts = 2
            acquisitionRetryDelay = Duration.ZERO
        }
        val lease = testLease(workerId = 2)
        val calls = AtomicInteger()

        val acquired = IdKitAutoConfigurationSupport.acquireConfigured(
            properties = properties,
            backend = "test",
            tryAcquire = { workerId ->
                calls.incrementAndGet()
                if (workerId == 2) lease else null
            },
        )

        assertSame(lease, acquired)
        assertEquals(3, calls.get())
    }

    @Test
    fun `a fixed worker id is the only one tried`() {
        val properties = IdKitProperties().apply { workerCount = 8; workerId = 5; acquisitionAttempts = 2; acquisitionRetryDelay = Duration.ZERO }
        val tried = CopyOnWriteArrayList<Int>()

        assertThrows<IllegalStateException> {
            IdKitAutoConfigurationSupport.acquireConfigured(properties, "test", { tried += it; null })
        }

        assertEquals(listOf(5, 5), tried.toList())
    }

    @Test
    fun `a backend failure is reported and retried until a later attempt succeeds`() {
        val properties = IdKitProperties().apply { workerCount = 2; acquisitionAttempts = 3; acquisitionRetryDelay = Duration.ZERO }
        val lease = testLease(workerId = 0)
        val attempts = AtomicInteger()
        val reported = CopyOnWriteArrayList<Triple<Int, Boolean, String?>>()

        val acquired = IdKitAutoConfigurationSupport.acquireConfigured(
            properties = properties,
            backend = "test",
            tryAcquire = { if (attempts.incrementAndGet() <= 2) throw IllegalStateException("backend down ${attempts.get()}") else lease },
            onFailure = { attempt, retrying, failure -> reported += Triple(attempt, retrying, failure.message) },
        )

        assertSame(lease, acquired)
        assertEquals(listOf(Triple(1, true, "backend down 1"), Triple(2, true, "backend down 2")), reported.toList())
    }

    @Test
    fun `a checked backend exception such as SQLException is retried like any other failure`() {
        val properties = IdKitProperties().apply { workerCount = 1; acquisitionAttempts = 2; acquisitionRetryDelay = Duration.ZERO }
        val lease = testLease(workerId = 0)
        val attempts = AtomicInteger()

        val acquired = IdKitAutoConfigurationSupport.acquireConfigured(
            properties = properties,
            backend = "test",
            tryAcquire = { if (attempts.incrementAndGet() == 1) throw SQLException("connection refused", "08001") else lease },
        )

        assertSame(lease, acquired)
        assertEquals(2, attempts.get())
    }

    @Test
    fun `exhausted attempts fail with the last backend failure in the message`() {
        val properties = IdKitProperties().apply { workerCount = 2; datacenterId = 3; acquisitionAttempts = 2; acquisitionRetryDelay = Duration.ZERO }
        val attempts = AtomicInteger()
        val reported = CopyOnWriteArrayList<Pair<Int, Boolean>>()

        val ex = assertThrows<IllegalStateException> {
            IdKitAutoConfigurationSupport.acquireConfigured(
                properties = properties,
                backend = "JDBC",
                tryAcquire = { throw IllegalStateException("failure ${attempts.incrementAndGet()}") },
                onFailure = { attempt, retrying, _ -> reported += attempt to retrying },
            )
        }

        assertEquals(
            "No idkit JDBC worker identity is available or the lease backend did not recover: " +
                "workerCount=2, datacenterId=3; lastFailure=failure 2",
            ex.message,
        )
        assertEquals(listOf(1 to true, 2 to false), reported.toList(), "the last attempt is reported as not retrying")
    }

    @Test
    fun `a fully occupied range fails without a lastFailure suffix`() {
        val properties = IdKitProperties().apply { workerCount = 2; acquisitionAttempts = 1 }

        val ex = assertThrows<IllegalStateException> {
            IdKitAutoConfigurationSupport.acquireConfigured(properties, "Redis", { null })
        }

        assertEquals(
            "No idkit Redis worker identity is available or the lease backend did not recover: workerCount=2, datacenterId=0",
            ex.message,
        )
    }

    @Test
    fun `the retry delay is waited between attempts but not after the last one`() {
        val properties = IdKitProperties().apply { workerCount = 1; acquisitionAttempts = 3; acquisitionRetryDelay = Duration.ofMillis(100) }
        val started = System.nanoTime()

        assertThrows<IllegalStateException> { IdKitAutoConfigurationSupport.acquireConfigured(properties, "test", { null }) }

        val elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)
        assertTrue(elapsed in 200..1_500, "two delays of 100 ms expected, took $elapsed ms")
    }

    // --- sleeping ------------------------------------------------------------------------------

    @Test
    fun `an interrupted retry delay fails and keeps the interrupt flag`() {
        Thread.currentThread().interrupt()
        try {
            val ex = assertThrows<IllegalStateException> { IdKitAutoConfigurationSupport.sleepBeforeRetry(10_000, "JDBC") }
            assertEquals("Interrupted while retrying JDBC worker lease acquisition", ex.message)
            assertTrue(ex.cause is InterruptedException)
            assertTrue(Thread.currentThread().isInterrupted)
        } finally {
            Thread.interrupted()
        }
    }

    @Test
    fun `a zero retry delay and a zero startup jitter return immediately even when interrupted`() {
        Thread.currentThread().interrupt()
        try {
            assertDoesNotThrow { IdKitAutoConfigurationSupport.sleepBeforeRetry(0, "JDBC") }
            assertDoesNotThrow { IdKitAutoConfigurationSupport.sleepStartupJitter(0) }
            assertDoesNotThrow { IdKitAutoConfigurationSupport.sleepStartupJitter(-5) }
        } finally {
            assertTrue(Thread.interrupted(), "nothing slept, so the flag is still set")
        }
    }

    @Test
    fun `startup jitter sleeps at most the configured bound`() {
        repeat(5) {
            val started = System.nanoTime()
            IdKitAutoConfigurationSupport.sleepStartupJitter(50)
            assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started) < 1_000)
        }
    }

    @Test
    fun `an interrupted startup jitter fails and keeps the interrupt flag`() {
        Thread.currentThread().interrupt()
        try {
            val ex = assertThrows<IllegalStateException> { IdKitAutoConfigurationSupport.sleepStartupJitter(Long.MAX_VALUE - 1) }
            assertEquals("Interrupted during idkit startup jitter", ex.message)
            assertTrue(Thread.currentThread().isInterrupted)
        } finally {
            Thread.interrupted()
        }
        assertFalse(Thread.currentThread().isInterrupted)
    }

    private fun testLease(workerId: Int): WorkerIdLease = object : WorkerIdLease {
        override val workerId: Int = workerId
        override val datacenterId: Int = 0
        override fun close() = Unit
    }
}
