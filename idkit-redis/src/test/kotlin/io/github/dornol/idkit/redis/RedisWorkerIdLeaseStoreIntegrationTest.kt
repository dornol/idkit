package io.github.dornol.idkit.redis

import io.github.dornol.idkit.IdGenerator
import io.github.dornol.idkit.worker.LeasedIdGenerator
import io.github.dornol.idkit.worker.RecoveringLeasedIdGenerator
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertDoesNotThrow
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.assertThrows
import org.testcontainers.containers.GenericContainer
import org.testcontainers.containers.wait.strategy.Wait
import org.testcontainers.utility.DockerImageName
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import io.lettuce.core.RedisClient

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class RedisWorkerIdLeaseStoreIntegrationTest {
    private lateinit var redis: GenericContainer<*>
    private lateinit var client: RedisClient
    private lateinit var connection: io.lettuce.core.api.StatefulRedisConnection<String, String>
    private lateinit var scheduler: java.util.concurrent.ScheduledExecutorService
    private lateinit var store: RedisWorkerIdLeaseStore

    @BeforeAll
    fun startRedis() {
        val dockerAvailable = runCatching {
            org.testcontainers.DockerClientFactory.instance().isDockerAvailable
        }.getOrDefault(false)
        if (!dockerAvailable && System.getProperty("idkit.requireIntegrationTests").toBoolean()) {
            error("Docker is required for Redis integration tests")
        }
        assumeTrue(dockerAvailable, "Docker is unavailable; skipping Redis integration tests")

        redis = GenericContainer(DockerImageName.parse("redis:7-alpine"))
            .withExposedPorts(6379)
            // An open mapped port is not proof that Redis answers yet; wait for the server itself.
            .waitingFor(Wait.forLogMessage(".*Ready to accept connections.*", 1))
        redis.start()
        client = RedisClient.create("redis://${redis.host}:${redis.getMappedPort(6379)}")
        connection = client.connect()
        scheduler = Executors.newScheduledThreadPool(2)
        store = RedisWorkerIdLeaseStore(connection.sync(), scheduler, keyPrefix = "test:idkit:worker")
    }

    @AfterAll
    fun stopRedis() {
        if (::scheduler.isInitialized) scheduler.shutdownNow()
        if (::connection.isInitialized) connection.close()
        if (::client.isInitialized) client.shutdown()
        if (::redis.isInitialized) redis.stop()
    }

    @Test
    fun `runs against the expected Lettuce version`() {
        // Set by integrationTestOldestLettuce; proves the forced version is really on the classpath.
        val expected = System.getProperty("idkit.expectedLettuceVersion") ?: return
        val jar = RedisClient::class.java.protectionDomain.codeSource.location.path
        assertTrue(jar.contains(expected), "expected Lettuce $expected but loaded $jar")
    }

    @Test
    fun `acquire is atomic and conflicting worker identity is rejected`() {
        val first = store.acquireAny(workerCount = 4, datacenterId = 1, owner = "node-a", ttlMillis = 2_000)
        assertEquals(0, first.workerId)

        val second = store.tryAcquire(0, 1, "node-b", 2_000)
        assertTrue(second == null)

        first.close()
        val afterRelease = store.tryAcquire(0, 1, "node-b", 2_000)
        assertNotNull(afterRelease)
        afterRelease?.close()
    }

    @Test
    fun `heartbeat keeps lease alive beyond its initial ttl`() {
        val lease = store.tryAcquire(2, 0, "node-heartbeat", 900)
        assertNotNull(lease)

        Thread.sleep(1_500)

        assertTrue(lease!!.isValid)
        val competing = store.tryAcquire(2, 0, "node-other", 900)
        assertTrue(competing == null)
        lease.close()
    }

    @Test
    fun `lease becomes invalid when heartbeat scheduler is stopped before ttl expiry`() {
        val isolatedScheduler = Executors.newSingleThreadScheduledExecutor()
        val isolatedStore = RedisWorkerIdLeaseStore(
            connection.sync(),
            isolatedScheduler,
            keyPrefix = "test:deadline:worker",
        )
        val lease = isolatedStore.tryAcquire(0, 9, "deadline", 150)!!
        isolatedScheduler.shutdownNow()

        Thread.sleep(250)

        assertFalse(lease.isValid)
        lease.close()
        connection.sync().del("test:deadline:worker:0:9")
    }

    @Test
    fun `foreign owner cannot release an existing lease`() {
        val lease = store.tryAcquire(3, 0, "node-owner", 2_000)
        assertNotNull(lease)

        val commands = connection.sync()
        commands.set("test:idkit:worker:0:3", "foreign-owner")
        lease!!.close()

        assertEquals("foreign-owner", commands.get("test:idkit:worker:0:3"))
        commands.del("test:idkit:worker:0:3")
    }

    @Test
    fun `heartbeat loss invalidates lease and leased generator fails closed`() {
        val lease = store.tryAcquire(1, 0, "node-fail-closed", 900)
        assertNotNull(lease)
        val generator = LeasedIdGenerator(object : IdGenerator<Long> {
            override fun nextId(): Long = 123L
        }, lease!!)
        assertEquals(123L, generator.nextId())

        connection.sync().set("test:idkit:worker:0:1", "foreign-owner")
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
        while (lease.isValid && System.nanoTime() < deadline) Thread.sleep(50)

        assertFalse(lease.isValid)
        assertThrows<IllegalStateException> { generator.nextId() }
        connection.sync().del("test:idkit:worker:0:1")
    }

    @Test
    fun `inspect reports ttl and shutdown releases active lease`() {
        val closableStore = RedisWorkerIdLeaseStore(connection.sync(), scheduler, keyPrefix = "test:closable")
        val lease = closableStore.tryAcquire(0, 2, "inspect", 5_000)
        assertNotNull(lease)
        val held = closableStore.inspect(0, 2)
        assertTrue(held.isHeld)
        assertEquals("inspect", held.owner)
        assertNotNull(held.tokenFingerprint)
        assertTrue(held.fencingToken > 0)
        assertTrue(held.remainingTtlMillis > 0)

        closableStore.close()
        closableStore.close()

        assertFalse(closableStore.inspect(0, 2).isHeld)
        assertFalse(lease!!.isValid)
        assertThrows<IllegalStateException> {
            closableStore.tryAcquire(0, 2, "after-close", 5_000)
        }
    }

    @Test
    fun `heartbeat failure invokes callback once`() {
        val failures = CopyOnWriteArrayList<Throwable>()
        val callbackStore = RedisWorkerIdLeaseStore(
            connection.sync(),
            scheduler,
            keyPrefix = "test:callback:worker",
            failureListener = RedisLeaseFailureListener { _, _, cause -> failures += cause },
        )
        val lease = callbackStore.tryAcquire(0, 0, "callback", 300)!!
        connection.sync().set("test:callback:worker:0:0", "foreign")

        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
        while (failures.isEmpty() && System.nanoTime() < deadline) Thread.sleep(25)
        assertFalse(lease.isValid)
        assertEquals(1, failures.size)
        lease.close()
        connection.sync().del("test:callback:worker:0:0")
    }

    @Test
    fun `acquire retries until an occupied worker is released`() {
        val occupied = store.tryAcquire(0, 10, "occupied", 5_000)!!
        scheduler.schedule({ occupied.close() }, 100, TimeUnit.MILLISECONDS)

        val acquired = store.acquireAny(
            workerCount = 1,
            datacenterId = 10,
            owner = "retrying",
            ttlMillis = 2_000,
            acquisitionAttempts = 4,
            acquisitionRetryDelayMillis = 150,
        )

        assertEquals("retrying", store.inspect(0, 10).owner)
        acquired.close()
    }

    @Test
    fun `ownership loss invalidates the lease on the first failed heartbeat`() {
        val key = "test:threshold:2:11:0"
        val heartbeatFailures = AtomicInteger()
        val resilientStore = RedisWorkerIdLeaseStore(
            connection.sync(),
            scheduler,
            keyPrefix = "test:threshold:2",
            metrics = object : RedisLeaseMetrics {
                override fun acquired() = Unit
                override fun acquisitionFailed() = Unit
                override fun heartbeatSucceeded() = Unit
                override fun heartbeatFailed() { heartbeatFailures.incrementAndGet() }
                override fun released() = Unit
                override fun activeLeases(count: Int) = Unit
            },
        )
        val lease = resilientStore.tryAcquire(0, 11, "resilient", 900)!!
        // Another owner now holds the key: a definitive loss, not a transient backend error.
        connection.sync().set(key, "foreign")

        eventually { !lease.isValid }
        assertEquals(1, heartbeatFailures.get(), "the first definitive loss must invalidate the lease")
        lease.close()
        assertEquals("foreign", connection.sync().get(key), "an invalidated lease must not release a foreign key")
        connection.sync().del(key, "test:threshold:2:fence:11:0")
    }

    @Test
    fun `local deadline is anchored to request time so slow responses cannot extend it`() {
        val prefix = "test:latency"
        val key = "$prefix:14:0"
        val delayNextEval = AtomicBoolean(true)
        val slowCommands = delayedEvalCommands(connection.sync(), delayNextEval, delayMillis = 400)
        val latencyStore = RedisWorkerIdLeaseStore(
            slowCommands,
            scheduler,
            keyPrefix = prefix,
        )
        try {
            val lease = latencyStore.tryAcquire(0, 14, "latency", 1_000)!!
            val localRemaining = lease.remainingTtlMillis!!
            val redisRemaining = connection.sync().pttl(key)!!
            // Redis started its TTL ~400 ms before the response arrived. The local view must not
            // claim more remaining time than Redis actually has (small margin for scheduling).
            assertTrue(
                localRemaining <= redisRemaining + 50,
                "local=${localRemaining}ms must not exceed redis=${redisRemaining}ms",
            )
            lease.close()
        } finally {
            latencyStore.close()
            connection.sync().del(key, "$prefix:fence:14:0")
        }
    }

    // --- exact fencing-token comparison (no double precision loss) -----------------------------

    private val twoPow53 = 9_007_199_254_740_992L // 2^53: doubles cannot represent 2^53 + 1

    @Test
    fun `Redis fencing validator distinguishes tokens above 2^53`() {
        val validator = RedisFencingTokenValidator(connection.sync(), "test:fencing-precision")
        try {
            assertTrue(validator.accept("orders", twoPow53))
            assertTrue(validator.accept("orders", twoPow53 + 1), "2^53 + 1 is newer than 2^53")
            assertFalse(validator.accept("orders", twoPow53 + 1), "an equal token is stale")
            assertFalse(validator.accept("orders", twoPow53), "an older token is stale")
            assertEquals(twoPow53 + 1, validator.current("orders"))

            assertTrue(validator.accept("orders", Long.MAX_VALUE - 1))
            assertTrue(validator.accept("orders", Long.MAX_VALUE))
            assertFalse(validator.accept("orders", Long.MAX_VALUE))
            assertEquals(Long.MAX_VALUE, validator.current("orders"))
        } finally {
            connection.sync().del("test:fencing-precision:orders")
        }
    }

    @Test
    fun `Redis fencing validator compares tokens of different lengths numerically`() {
        val validator = RedisFencingTokenValidator(connection.sync(), "test:fencing-length")
        try {
            assertTrue(validator.accept("orders", 9))
            // A plain string comparison would rank "10" below "9".
            assertTrue(validator.accept("orders", 10))
            assertFalse(validator.accept("orders", 9))
            assertTrue(validator.accept("orders", 100))
            assertFalse(validator.accept("orders", 99))
            assertEquals(100L, validator.current("orders"))
        } finally {
            connection.sync().del("test:fencing-length:orders")
        }
    }

    @Test
    fun `Redis fenced script distinguishes tokens above 2^53`() {
        val executor = RedisFencedScriptExecutor(connection.sync(), "test:fenced-precision")
        val operation = "redis.call('set', KEYS[2], ARGV[2])"
        val keys = arrayOf("test:fenced-precision:value")
        try {
            assertEquals(
                io.github.dornol.idkit.worker.FencedOperationResult.APPLIED,
                executor.execute("orders", twoPow53, operation, keys, arrayOf("first")),
            )
            assertEquals(
                io.github.dornol.idkit.worker.FencedOperationResult.APPLIED,
                executor.execute("orders", twoPow53 + 1, operation, keys, arrayOf("second")),
            )
            assertEquals(
                io.github.dornol.idkit.worker.FencedOperationResult.REJECTED_STALE,
                executor.execute("orders", twoPow53, operation, keys, arrayOf("stale")),
            )
            assertEquals("second", connection.sync().get("test:fenced-precision:value"))
            assertEquals((twoPow53 + 1).toString(), connection.sync().get("test:fenced-precision:orders"))
        } finally {
            connection.sync().del("test:fenced-precision:orders", "test:fenced-precision:value")
        }
    }

    @Test
    fun `a corrupted stored fencing token fails loudly instead of being compared`() {
        val validator = RedisFencingTokenValidator(connection.sync(), "test:fencing-corrupt")
        val executor = RedisFencedScriptExecutor(connection.sync(), "test:fencing-corrupt")
        try {
            for (corrupt in listOf("not-a-number", "0123", "-5", "1.5")) {
                connection.sync().set("test:fencing-corrupt:orders", corrupt)
                val validatorError = assertThrows<io.lettuce.core.RedisException> { validator.accept("orders", 7) }
                assertTrue(validatorError.message!!.contains("not a positive integer"), validatorError.message)
                assertThrows<io.lettuce.core.RedisException> {
                    executor.execute("orders", 7, "redis.call('set', KEYS[2], 'x')", arrayOf("test:fencing-corrupt:value"))
                }
                assertEquals(corrupt, connection.sync().get("test:fencing-corrupt:orders"), "value must be untouched")
                assertEquals(null, connection.sync().get("test:fencing-corrupt:value"), "side effect must not run")
            }
        } finally {
            connection.sync().del("test:fencing-corrupt:orders", "test:fencing-corrupt:value")
        }
    }

    // --- throwing metrics must not affect the heartbeat ----------------------------------------

    /** Metrics sink whose selected callbacks throw; counts heartbeat failures before throwing. */
    private class ThrowingRedisMetrics(
        private val throwOnAcquire: Boolean,
        private val throwOnHeartbeat: Boolean,
    ) : RedisLeaseMetrics {
        val heartbeatFailures = AtomicInteger()
        val heartbeatSuccesses = AtomicInteger()
        override fun acquired() { if (throwOnAcquire) error("metrics down: acquired") }
        override fun acquisitionFailed() { if (throwOnAcquire) error("metrics down: acquisitionFailed") }
        override fun heartbeatSucceeded() {
            heartbeatSuccesses.incrementAndGet()
            if (throwOnHeartbeat) error("metrics down: heartbeatSucceeded")
        }
        override fun heartbeatFailed() {
            heartbeatFailures.incrementAndGet()
            if (throwOnHeartbeat) error("metrics down: heartbeatFailed")
        }
        override fun released() { if (throwOnAcquire) error("metrics down: released") }
        override fun activeLeases(count: Int) { if (throwOnAcquire) error("metrics down: activeLeases") }
    }

    @Test
    fun `lease is acquired and keeps renewing when every metrics callback throws`() {
        val prefix = "test:metrics-all"
        val metrics = ThrowingRedisMetrics(throwOnAcquire = true, throwOnHeartbeat = true)
        val metricsStore = RedisWorkerIdLeaseStore(connection.sync(), scheduler, keyPrefix = prefix, metrics = metrics)
        try {
            val lease = metricsStore.tryAcquire(0, 15, "metrics-all", 600)
            assertNotNull(lease, "a throwing metrics sink must not make acquisition fail")

            // Well past two TTLs: only an uninterrupted heartbeat keeps the lease alive.
            Thread.sleep(1_500)
            assertTrue(metrics.heartbeatSuccesses.get() >= 3, "heartbeat must keep running: ${metrics.heartbeatSuccesses}")
            assertTrue(lease!!.isValid)
            assertTrue(connection.sync().pttl("$prefix:15:0")!! > 0)
            assertTrue(metricsStore.tryAcquire(0, 15, "rival", 600) == null)

            assertDoesNotThrow { lease.close() }
            assertFalse(metricsStore.inspect(0, 15).isHeld, "close must still release the key")
        } finally {
            metricsStore.close()
            connection.sync().del("$prefix:15:0", "$prefix:fence:15:0")
        }
    }

    @Test
    fun `transient backend errors with a throwing failure metric do not stop the heartbeat`() {
        val prefix = "test:metrics-transient"
        val failEvals = AtomicBoolean(false)
        val metrics = ThrowingRedisMetrics(throwOnAcquire = false, throwOnHeartbeat = true)
        val flakyStore = RedisWorkerIdLeaseStore(
            failingEvalCommands(connection.sync(), failEvals),
            scheduler,
            keyPrefix = prefix,
            metrics = metrics,
        )
        try {
            val lease = flakyStore.tryAcquire(0, 16, "metrics-transient", 900)!!
            failEvals.set(true)
            eventually { metrics.heartbeatFailures.get() >= 1 }
            failEvals.set(false)

            // Before the fix the first throwing heartbeatFailed() cancelled the periodic task and
            // the lease lapsed at its local deadline (900 ms). It must now renew again.
            val successesAfterOutage = metrics.heartbeatSuccesses.get()
            Thread.sleep(1_500)
            assertTrue(metrics.heartbeatSuccesses.get() > successesAfterOutage, "heartbeat must resume")
            assertTrue(lease.isValid, "lease must survive a transient outage shorter than its TTL")
            lease.close()
        } finally {
            flakyStore.close()
            connection.sync().del("$prefix:16:0", "$prefix:fence:16:0")
        }
    }

    @Test
    fun `ownership loss is detected by the heartbeat even when metrics throw`() {
        val prefix = "test:metrics-loss"
        val key = "$prefix:17:0"
        val causes = CopyOnWriteArrayList<Throwable>()
        val metrics = ThrowingRedisMetrics(throwOnAcquire = false, throwOnHeartbeat = true)
        val lossStore = RedisWorkerIdLeaseStore(
            connection.sync(),
            scheduler,
            keyPrefix = prefix,
            metrics = metrics,
            failureListener = RedisLeaseFailureListener { _, _, cause -> causes += cause },
        )
        try {
            // TTL 3 s, heartbeat every 1 s: the heartbeat must notice the loss long before the
            // local deadline would invalidate the lease on its own.
            val lease = lossStore.tryAcquire(0, 17, "metrics-loss", 3_000)!!
            connection.sync().set(key, "foreign")

            eventually(timeoutMillis = 2_500) { causes.isNotEmpty() }
            assertEquals(1, causes.size)
            assertTrue(
                causes.single().message!!.contains("was lost"),
                "must be invalidated by the heartbeat, not by the local deadline: ${causes.single().message}",
            )
            assertFalse(lease.isValid)
            lease.close()
            assertEquals("foreign", connection.sync().get(key))
        } finally {
            lossStore.close()
            connection.sync().del(key, "$prefix:fence:17:0")
        }
    }

    /** Wraps [delegate] so every `eval` fails with a connection-style error while [failing] is set. */
    @Suppress("UNCHECKED_CAST")
    private fun failingEvalCommands(
        delegate: io.lettuce.core.api.sync.RedisCommands<String, String>,
        failing: AtomicBoolean,
    ): io.lettuce.core.api.sync.RedisCommands<String, String> =
        java.lang.reflect.Proxy.newProxyInstance(
            javaClass.classLoader,
            arrayOf(io.lettuce.core.api.sync.RedisCommands::class.java),
        ) { _, method, args ->
            if (method.name == "eval" && failing.get()) {
                throw io.lettuce.core.RedisConnectionException("simulated connection loss")
            }
            try {
                method.invoke(delegate, *(args ?: emptyArray()))
            } catch (e: java.lang.reflect.InvocationTargetException) {
                throw e.targetException
            }
        } as io.lettuce.core.api.sync.RedisCommands<String, String>

    /** Wraps [delegate] so the next `eval` sleeps *after* Redis executed it (slow response). */
    @Suppress("UNCHECKED_CAST")
    private fun delayedEvalCommands(
        delegate: io.lettuce.core.api.sync.RedisCommands<String, String>,
        delayNext: AtomicBoolean,
        delayMillis: Long,
    ): io.lettuce.core.api.sync.RedisCommands<String, String> =
        java.lang.reflect.Proxy.newProxyInstance(
            javaClass.classLoader,
            arrayOf(io.lettuce.core.api.sync.RedisCommands::class.java),
        ) { _, method, args ->
            val result = try {
                method.invoke(delegate, *(args ?: emptyArray()))
            } catch (e: java.lang.reflect.InvocationTargetException) {
                throw e.targetException
            }
            if (method.name == "eval" && delayNext.getAndSet(false)) Thread.sleep(delayMillis)
            result
        } as io.lettuce.core.api.sync.RedisCommands<String, String>

    @Test
    fun `release backend failure does not escape close and invalidates locally`() {
        val isolatedClient = RedisClient.create("redis://${redis.host}:${redis.getMappedPort(6379)}")
        val isolatedConnection = isolatedClient.connect()
        val isolatedScheduler = Executors.newSingleThreadScheduledExecutor()
        try {
            val isolatedStore = RedisWorkerIdLeaseStore(
                isolatedConnection.sync(),
                isolatedScheduler,
                keyPrefix = "test:release-failure",
            )
            val lease = isolatedStore.tryAcquire(0, 12, "release-failure", 5_000)!!
            isolatedConnection.close()

            assertDoesNotThrow { lease.close() }
            assertFalse(lease.isValid)
        } finally {
            isolatedScheduler.shutdownNow()
            isolatedClient.shutdown()
        }
    }

    @Test
    fun `scheduler registration failure rolls back the acquired Redis lease`() {
        val rejectedScheduler = Executors.newSingleThreadScheduledExecutor()
        rejectedScheduler.shutdownNow()
        val rejectedStore = RedisWorkerIdLeaseStore(
            connection.sync(),
            rejectedScheduler,
            keyPrefix = "test:scheduler-rejected",
        )

        assertThrows<RuntimeException> {
            rejectedStore.tryAcquire(0, 13, "scheduler-rejected", 5_000)
        }
        assertFalse(rejectedStore.inspect(0, 13).isHeld)
        connection.sync().del("test:scheduler-rejected:13:0", "test:scheduler-rejected:fence:13:0")
    }

    @Test
    fun `recovery reacquires another Redis worker after the current lease is lost`() {
        val keyPrefix = "test:recovery"
        val initialStore = RedisWorkerIdLeaseStore(connection.sync(), scheduler, keyPrefix = keyPrefix)
        val initialLease = initialStore.tryAcquire(0, 40, "recovery-original", 2_000)!!
        val generator = RecoveringLeasedIdGenerator(
            initialLease = initialLease,
            initialGenerator = workerGenerator(initialLease),
            scheduler = scheduler,
            recoveryRetryDelayMillis = 50,
            acquire = {
                initialStore.acquireAny(2, 40, "recovery-replacement", 2_000)
            },
            generatorFactory = ::workerGenerator,
        )

        try {
            assertEquals(0L, generator.nextId())
            connection.sync().set("$keyPrefix:40:0", "foreign-owner")

            eventually { generator.currentLease.workerId == 1 }
            assertEquals(1L, generator.nextId())
        } finally {
            generator.close()
            connection.sync().del(
                "$keyPrefix:40:0",
                "$keyPrefix:40:1",
                "$keyPrefix:fence:40:0",
                "$keyPrefix:fence:40:1",
            )
        }
    }

    private fun workerGenerator(lease: io.github.dornol.idkit.worker.WorkerIdLease): IdGenerator<Long> =
        object : IdGenerator<Long> {
            override fun nextId(): Long = lease.workerId.toLong()
        }

    private fun eventually(timeoutMillis: Long = 5_000, condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis)
        while (System.nanoTime() < deadline) {
            if (condition()) return
            Thread.sleep(25)
        }
        assertTrue(condition())
    }

    @Test
    fun `Redis fencing validator rejects stale tokens atomically`() {
        val validator = RedisFencingTokenValidator(connection.sync(), "test:fencing")

        assertTrue(validator.accept("orders", 10))
        assertFalse(validator.accept("orders", 9))
        assertTrue(validator.accept("orders", 11))
        assertEquals(11L, validator.current("orders"))
        connection.sync().del("test:fencing:orders")
    }

    @Test
    fun `Redis fencing validator survives a concurrent token stress burst`() {
        val validator = RedisFencingTokenValidator(connection.sync(), "test:fencing-stress")
        val workers = Executors.newFixedThreadPool(16)
        try {
            val futures = (1L..256L).map { token ->
                workers.submit {
                    client.connect().use { ownedConnection ->
                        RedisFencingTokenValidator(ownedConnection.sync(), "test:fencing-stress")
                            .accept("orders", token)
                    }
                }
            }
            futures.forEach { it.get(20, TimeUnit.SECONDS) }
            assertEquals(256L, validator.current("orders"))
        } finally {
            workers.shutdownNow()
            connection.sync().del("test:fencing-stress:orders")
        }
    }

    @Test
    fun `Redis fenced script rejects stale side effects atomically`() {
        val executor = RedisFencedScriptExecutor(connection.sync(), "test:fenced-script")
        val operation = "redis.call('set', KEYS[2], ARGV[2])"

        assertEquals(
            io.github.dornol.idkit.worker.FencedOperationResult.APPLIED,
            executor.execute("orders", 10, operation, arrayOf("test:fenced-script:value"), arrayOf("value-10")),
        )
        assertEquals(
            io.github.dornol.idkit.worker.FencedOperationResult.REJECTED_STALE,
            executor.execute("orders", 9, operation, arrayOf("test:fenced-script:value"), arrayOf("value-9")),
        )
        assertEquals("value-10", connection.sync().get("test:fenced-script:value"))
        connection.sync().del("test:fenced-script:orders", "test:fenced-script:value")
    }

    @Test
    fun `Redis fenced script advances the token even when the operation returns early`() {
        val executor = RedisFencedScriptExecutor(connection.sync(), "test:fenced-return")
        val operation = "redis.call('set', KEYS[2], ARGV[2]); return 'done' -- trailing comment"

        assertEquals(
            io.github.dornol.idkit.worker.FencedOperationResult.APPLIED,
            executor.execute("orders", 5, operation, arrayOf("test:fenced-return:value"), arrayOf("v5")),
        )
        assertEquals("5", connection.sync().get("test:fenced-return:orders"), "token must advance")
        assertEquals(
            io.github.dornol.idkit.worker.FencedOperationResult.REJECTED_STALE,
            executor.execute("orders", 5, operation, arrayOf("test:fenced-return:value"), arrayOf("again")),
        )
        assertEquals("v5", connection.sync().get("test:fenced-return:value"))
        connection.sync().del("test:fenced-return:orders", "test:fenced-return:value")
    }

    @Test
    fun `Redis fenced script treats return 0 as an abort that does not consume the token`() {
        val executor = RedisFencedScriptExecutor(connection.sync(), "test:fenced-abort")
        // Skip the write when the value is already current — a common conditional-abort idiom.
        val operation = "if redis.call('get', KEYS[2]) == ARGV[2] then return 0 end; redis.call('set', KEYS[2], ARGV[2])"
        val keys = arrayOf("test:fenced-abort:value")
        val applied = io.github.dornol.idkit.worker.FencedOperationResult.APPLIED
        val rejected = io.github.dornol.idkit.worker.FencedOperationResult.REJECTED_STALE
        try {
            assertEquals(applied, executor.execute("orders", 5, operation, keys, arrayOf("v1")))
            assertEquals("5", connection.sync().get("test:fenced-abort:orders"))

            assertEquals(rejected, executor.execute("orders", 6, operation, keys, arrayOf("v1")), "aborted")
            assertEquals("5", connection.sync().get("test:fenced-abort:orders"), "an abort must not advance the token")

            // Token 6 was not consumed by the abort, so it can still apply a real change.
            assertEquals(applied, executor.execute("orders", 6, operation, keys, arrayOf("v2")))
            assertEquals("6", connection.sync().get("test:fenced-abort:orders"))
            assertEquals("v2", connection.sync().get("test:fenced-abort:value"))
        } finally {
            connection.sync().del("test:fenced-abort:orders", "test:fenced-abort:value")
        }
    }

    @Test
    fun `Redis fenced script return values other than false or 0 count as applied`() {
        val executor = RedisFencedScriptExecutor(connection.sync(), "test:fenced-returns")
        val applied = io.github.dornol.idkit.worker.FencedOperationResult.APPLIED
        val rejected = io.github.dornol.idkit.worker.FencedOperationResult.REJECTED_STALE
        try {
            assertEquals(rejected, executor.execute("a", 1, "return false"))
            assertEquals(null, connection.sync().get("test:fenced-returns:a"), "return false aborts")
            assertEquals(rejected, executor.execute("a", 1, "return 0"))
            assertEquals(null, connection.sync().get("test:fenced-returns:a"), "return 0 aborts")

            var token = 1L
            for (body in listOf("return 1", "return 'ok'", "return true", "local x = 1", "return {}")) {
                token++
                assertEquals(applied, executor.execute("a", token, body), "'$body' must apply")
                assertEquals(token.toString(), connection.sync().get("test:fenced-returns:a"), "'$body' advances the token")
            }
        } finally {
            connection.sync().del("test:fenced-returns:a")
        }
    }

    @Test
    fun `Redis fenced script does not advance token when operation script fails`() {
        val executor = RedisFencedScriptExecutor(connection.sync(), "test:fenced-error")
        assertThrows<RuntimeException> {
            executor.execute("orders", 10, "redis.call('does-not-exist', KEYS[2]); return 1", arrayOf("test:fenced-error:value"))
        }
        assertEquals(null, connection.sync().get("test:fenced-error:orders"))
    }

    @Test
    fun `Redis fenced scripts serialize concurrent token updates`() {
        val workers = Executors.newFixedThreadPool(8)
        try {
            val futures = (1L..32L).map { token ->
                workers.submit {
                    client.connect().use { ownedConnection ->
                        RedisFencedScriptExecutor(ownedConnection.sync(), "test:fenced-concurrent")
                            .execute("orders", token, "local applied = 1")
                    }
                }
            }
            futures.forEach { it.get(10, TimeUnit.SECONDS) }
            assertEquals("32", connection.sync().get("test:fenced-concurrent:orders"))
            connection.sync().del("test:fenced-concurrent:orders")
        } finally {
            workers.shutdownNow()
        }
    }

    // --- acquisition against a failing backend, heartbeat configuration, inspect ---------------

    @Test
    fun `acquireAny retries through a transient backend outage`() {
        val failing = AtomicBoolean(true)
        val flakyStore = RedisWorkerIdLeaseStore(
            failingEvalCommands(connection.sync(), failing), scheduler, keyPrefix = "test:acquire-outage",
        )
        scheduler.schedule({ failing.set(false) }, 300, TimeUnit.MILLISECONDS)

        val lease = flakyStore.acquireAny(
            workerCount = 1,
            datacenterId = 20,
            owner = "outage-survivor",
            ttlMillis = 5_000,
            acquisitionAttempts = 20,
            acquisitionRetryDelayMillis = 100,
        )

        assertEquals("outage-survivor", flakyStore.inspect(0, 20).owner)
        lease.close()
        connection.sync().del("test:acquire-outage:20:0", "test:acquire-outage:fence:20:0")
    }

    @Test
    fun `acquireAny reports the last backend failure once every attempt failed`() {
        val evals = AtomicInteger()
        val failingStore = RedisWorkerIdLeaseStore(
            countingEvalCommands(failingEvalCommands(connection.sync(), AtomicBoolean(true)), evals),
            scheduler,
            keyPrefix = "test:acquire-doomed",
        )

        val ex = assertThrows<IllegalStateException> {
            failingStore.acquireAny(workerCount = 2, datacenterId = 21, owner = "doomed", acquisitionAttempts = 3)
        }

        assertTrue(ex.cause is io.lettuce.core.RedisConnectionException, "cause: ${ex.cause}")
        assertEquals(3, evals.get(), "a failed attempt stops at the first failing worker id")
    }

    @Test
    fun `an interrupt during the retry delay stops acquisition and keeps the interrupt flag`() {
        val failingStore = RedisWorkerIdLeaseStore(
            failingEvalCommands(connection.sync(), AtomicBoolean(true)), scheduler, keyPrefix = "test:acquire-interrupt",
        )
        Thread.currentThread().interrupt()
        try {
            val started = System.nanoTime()
            val ex = assertThrows<IllegalStateException> {
                failingStore.acquireAny(1, 22, "interrupted", acquisitionAttempts = 5, acquisitionRetryDelayMillis = 10_000)
            }
            assertTrue(ex.cause is InterruptedException, "cause: ${ex.cause}")
            assertTrue(Thread.currentThread().isInterrupted, "the interrupt flag must be restored")
            assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started) < 5_000)
        } finally {
            Thread.interrupted()
        }
    }

    @Test
    fun `heartbeat interval must be positive and shorter than the ttl`() {
        for (interval in listOf(0L, -1L)) {
            assertThrows<IllegalArgumentException> {
                RedisWorkerIdLeaseStore(connection.sync(), scheduler, heartbeatIntervalMillis = interval)
            }
        }
        val slowHeartbeat = RedisWorkerIdLeaseStore(
            connection.sync(), scheduler, keyPrefix = "test:slow-heartbeat", heartbeatIntervalMillis = 1_000,
        )

        assertThrows<IllegalArgumentException> { slowHeartbeat.tryAcquire(0, 23, "slow", 1_000) }

        assertFalse(slowHeartbeat.inspect(0, 23).isHeld, "a rejected lease must release the key it just claimed")
        connection.sync().del("test:slow-heartbeat:fence:23:0")
    }

    @Test
    fun `a configured heartbeat interval renews faster than the ttl default`() {
        val renewals = AtomicInteger()
        val fastStore = RedisWorkerIdLeaseStore(
            connection.sync(),
            scheduler,
            keyPrefix = "test:fast-heartbeat",
            heartbeatIntervalMillis = 100,
            metrics = object : RedisLeaseMetrics {
                override fun acquired() = Unit
                override fun acquisitionFailed() = Unit
                override fun heartbeatSucceeded() { renewals.incrementAndGet() }
                override fun heartbeatFailed() = Unit
                override fun released() = Unit
                override fun activeLeases(count: Int) = Unit
            },
        )
        val lease = fastStore.tryAcquire(0, 24, "fast", 30_000)!!

        // The default period would be ttl / 3 = 10 s; 100 ms must give several renewals quickly.
        eventually(timeoutMillis = 2_000) { renewals.get() >= 3 }
        lease.close()
        connection.sync().del("test:fast-heartbeat:fence:24:0")
    }

    @Test
    fun `inspect reads empty keys and values written without a fencing prefix`() {
        val inspectStore = RedisWorkerIdLeaseStore(connection.sync(), scheduler, keyPrefix = "test:inspect-raw")

        val empty = inspectStore.inspect(0, 25)
        assertFalse(empty.isHeld)
        assertEquals(null, empty.owner)
        assertEquals(null, empty.tokenFingerprint)
        assertEquals(0L, empty.fencingToken)

        connection.sync().psetex("test:inspect-raw:25:0", 5_000, "legacy-node:abc123")
        val legacy = inspectStore.inspect(0, 25)
        assertTrue(legacy.isHeld)
        assertEquals("legacy-node", legacy.owner)
        assertEquals(0L, legacy.fencingToken, "a value without a fencing prefix has no token")

        connection.sync().psetex("test:inspect-raw:25:0", 5_000, "notanumber|node:abc")
        assertEquals(0L, inspectStore.inspect(0, 25).fencingToken, "an unparsable token reads as 0")
        assertEquals("node", inspectStore.inspect(0, 25).owner)

        assertThrows<IllegalArgumentException> { inspectStore.inspect(-1, 0) }
        assertThrows<IllegalArgumentException> { inspectStore.inspect(0, -1) }
        connection.sync().del("test:inspect-raw:25:0")
    }

    /** Wraps [delegate] and counts `eval` calls in [counter]. */
    @Suppress("UNCHECKED_CAST")
    private fun countingEvalCommands(
        delegate: io.lettuce.core.api.sync.RedisCommands<String, String>,
        counter: AtomicInteger,
    ): io.lettuce.core.api.sync.RedisCommands<String, String> =
        java.lang.reflect.Proxy.newProxyInstance(
            javaClass.classLoader,
            arrayOf(io.lettuce.core.api.sync.RedisCommands::class.java),
        ) { _, method, args ->
            if (method.name == "eval") counter.incrementAndGet()
            try {
                method.invoke(delegate, *(args ?: emptyArray()))
            } catch (e: java.lang.reflect.InvocationTargetException) {
                throw e.targetException
            }
        } as io.lettuce.core.api.sync.RedisCommands<String, String>
}
