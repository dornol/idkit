package io.github.dornol.idkit.redis

import io.lettuce.core.api.sync.RedisCommands
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.lang.reflect.Proxy
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/** Argument checks of the Redis classes; they must fail before any Redis command is sent. */
class RedisArgumentTest {

    private val commandsSent = AtomicInteger()
    private val scheduler = Executors.newSingleThreadScheduledExecutor()

    /** Counts every command and fails it, like an unreachable server. */
    @Suppress("UNCHECKED_CAST")
    private val commands = Proxy.newProxyInstance(
        RedisCommands::class.java.classLoader,
        arrayOf(RedisCommands::class.java),
    ) { _, method, _ ->
        commandsSent.incrementAndGet()
        throw UnsupportedOperationException(method.name)
    } as RedisCommands<String, String>

    @AfterEach
    fun stopScheduler() {
        scheduler.shutdownNow()
    }

    @Test
    fun `lease store methods reject invalid arguments before sending a command`() {
        val store = RedisWorkerIdLeaseStore(commands, scheduler)
        val calls = listOf<Pair<String, () -> Unit>>(
            "workerId must be >= 0" to { store.tryAcquire(-1, 0, "o", 1_000) },
            "datacenterId must be >= 0" to { store.tryAcquire(0, -1, "o", 1_000) },
            "owner must not be blank" to { store.tryAcquire(0, 0, "", 1_000) },
            "owner must not be blank" to { store.tryAcquire(0, 0, " ", 1_000) },
            "ttlMillis must be > 0" to { store.tryAcquire(0, 0, "o", 0) },
            "ttlMillis must be > 0" to { store.tryAcquire(0, 0, "o", -1) },
            "workerCount must be > 0" to { store.acquireAny(0, owner = "o") },
            "acquisitionAttempts must be > 0" to { store.acquireAny(1, owner = "o", acquisitionAttempts = 0) },
            "acquisitionRetryDelayMillis must be >= 0" to { store.acquireAny(1, owner = "o", acquisitionRetryDelayMillis = -1) },
            "workerId must be >= 0" to { store.inspect(-1, 0) },
            "datacenterId must be >= 0" to { store.inspect(0, -1) },
        )
        for ((message, call) in calls) {
            assertEquals(message, assertThrows<IllegalArgumentException> { call() }.message)
        }
        assertEquals(0, commandsSent.get())
    }

    @Test
    fun `fencing classes reject blank resources, non-positive tokens, and blank scripts before sending a command`() {
        val validator = RedisFencingTokenValidator(commands)
        val executor = RedisFencedScriptExecutor(commands)
        for (resource in listOf("", "  ")) {
            assertEquals("resource must not be blank", assertThrows<IllegalArgumentException> { validator.current(resource) }.message)
            assertEquals("resource must not be blank", assertThrows<IllegalArgumentException> { validator.accept(resource, 1) }.message)
            assertEquals("resource must not be blank", assertThrows<IllegalArgumentException> { executor.execute(resource, 1, "return 1") }.message)
        }
        for (token in listOf(0L, -1L, Long.MIN_VALUE)) {
            assertEquals("fencingToken must be > 0", assertThrows<IllegalArgumentException> { validator.accept("r", token) }.message)
            assertEquals("fencingToken must be > 0", assertThrows<IllegalArgumentException> { executor.execute("r", token, "return 1") }.message)
        }
        for (script in listOf("", " \n ")) {
            assertEquals("operationScript must not be blank", assertThrows<IllegalArgumentException> { executor.execute("r", 1, script) }.message)
        }
        assertEquals(0, commandsSent.get())
    }

    @Test
    fun `a closed store rejects further use without sending a command`() {
        val store = RedisWorkerIdLeaseStore(commands, scheduler)
        store.close()
        assertThrows<IllegalStateException> { store.tryAcquire(0, 0, "o", 1_000) }
        assertThrows<IllegalStateException> { store.acquireAny(1, owner = "o") }
        assertEquals(0, commandsSent.get())
    }
}
