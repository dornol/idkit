package io.github.dornol.idkit.r2dbc

import io.r2dbc.spi.Connection
import io.r2dbc.spi.ConnectionFactory
import io.r2dbc.spi.ConnectionFactoryMetadata
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.reactivestreams.Publisher
import reactor.core.publisher.Mono
import java.time.Duration
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** Argument checks and blocking timeouts of the fencing classes; no database involved. */
class R2dbcFencingArgumentTest {

    private val opened = AtomicInteger()

    /** Counts connection attempts and never answers. */
    private val hanging = object : ConnectionFactory {
        override fun create(): Publisher<out Connection> = Mono.defer { opened.incrementAndGet(); Mono.never() }
        override fun getMetadata(): ConnectionFactoryMetadata = ConnectionFactoryMetadata { "hanging" }
    }

    @Test
    fun `constructors reject unsafe table names and non-positive timeouts`() {
        for (table in listOf("bad name", "x; DROP TABLE y", "1table", "")) {
            assertThrows<IllegalArgumentException> { R2dbcFencingTokenValidator(hanging, tableName = table) }
            assertThrows<IllegalArgumentException> { R2dbcFencedOperationExecutor(hanging, tableName = table) }
        }
        for (timeout in listOf(Duration.ZERO, Duration.ofMillis(-1))) {
            assertThrows<IllegalArgumentException> { R2dbcFencingTokenValidator(hanging, operationTimeout = timeout) }
            assertThrows<IllegalArgumentException> { R2dbcFencedOperationExecutor(hanging, operationTimeout = timeout) }
        }
    }

    @Test
    fun `invalid resources and tokens fail before any connection is opened`() {
        val validator = R2dbcFencingTokenValidator(hanging)
        val executor = R2dbcFencedOperationExecutor(hanging)
        for (resource in listOf("", "  ")) {
            assertThrows<IllegalArgumentException> { validator.accept(resource, 1) }
            assertThrows<IllegalArgumentException> { validator.acceptAsync(resource, 1) }
            assertThrows<IllegalArgumentException> { validator.current(resource) }
            assertThrows<IllegalArgumentException> { validator.currentAsync(resource) }
            assertThrows<IllegalArgumentException> { executor.executeWithConnection(resource, 1) { Mono.empty<Unit>() } }
            assertThrows<IllegalArgumentException> { executor.execute(resource, 1) {} }
        }
        for (token in listOf(0L, -1L, Long.MIN_VALUE)) {
            assertThrows<IllegalArgumentException> { validator.accept("r", token) }
            assertThrows<IllegalArgumentException> { validator.acceptAsync("r", token) }
            assertThrows<IllegalArgumentException> { executor.executeWithConnection("r", token) { Mono.empty<Unit>() } }
            assertThrows<IllegalArgumentException> { executor.execute("r", token) {} }
        }
        assertEquals(0, opened.get())
    }

    /** Never answers, and like oracle-r2dbc blocks the cancelling thread for a long time. */
    private val slowToCancel = object : ConnectionFactory {
        override fun create(): Publisher<out Connection> = Mono.never<Connection>().doOnCancel { Thread.sleep(5_000) }
        override fun getMetadata(): ConnectionFactoryMetadata = ConnectionFactoryMetadata { "slow-to-cancel" }
    }

    @Test
    fun `the blocking timeout holds when the driver blocks while cancelling`() {
        val timeout = Duration.ofMillis(200)
        val calls = listOf<() -> Unit>(
            { R2dbcFencingTokenValidator(slowToCancel, operationTimeout = timeout).accept("r", 1) },
            { R2dbcFencedOperationExecutor(slowToCancel, operationTimeout = timeout).execute("r", 1) {} },
            { R2dbcWorkerIdLeaseStore(slowToCancel, java.util.concurrent.Executors.newSingleThreadScheduledExecutor(), operationTimeout = timeout).tryAcquire(0, 0, "o", 1_000) },
        )
        for (call in calls) {
            val started = System.nanoTime()
            assertThrows<IllegalStateException> { call() }
            val elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)
            assertTrue(elapsed < 2_000, "took $elapsed ms; cancellation must not hold the caller")
        }
    }

    @Test
    fun `blocking calls give up after operationTimeout`() {
        val timeout = Duration.ofMillis(200)
        val validator = R2dbcFencingTokenValidator(hanging, operationTimeout = timeout)
        val executor = R2dbcFencedOperationExecutor(hanging, operationTimeout = timeout)
        val calls = listOf<() -> Unit>(
            { validator.initialize() },
            { validator.current("r") },
            { validator.accept("r", 1) },
            { executor.initialize() },
            { executor.execute("r", 1) {} },
        )
        for (call in calls) {
            val started = System.nanoTime()
            assertThrows<IllegalStateException> { call() }
            val elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)
            assertTrue(elapsed in 150..3_000, "took $elapsed ms")
        }
        assertEquals(calls.size, opened.get())
    }
}
