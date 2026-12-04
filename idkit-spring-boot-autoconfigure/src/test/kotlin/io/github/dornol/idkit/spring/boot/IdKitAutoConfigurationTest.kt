package io.github.dornol.idkit.spring.boot

import io.github.dornol.idkit.IdGenerator
import io.github.dornol.idkit.flake.FlakeIdGenerator
import io.github.dornol.idkit.nanoid.NanoIdGenerator
import io.github.dornol.idkit.ulid.UlidIdGenerator
import io.github.dornol.idkit.uuidv7.UuidV7IdGenerator
import io.github.dornol.idkit.worker.WorkerIdLease
import io.github.dornol.idkit.worker.LeaseRecoveryStatus
import org.springframework.boot.health.contributor.HealthIndicator
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.Test
import org.springframework.boot.autoconfigure.AutoConfigurations
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import java.util.function.Supplier

class IdKitAutoConfigurationTest {
    @Test
    fun `JDBC schema initialization is opt in by default`() {
        assertTrue(!IdKitProperties().jdbc.autoInitialize)
        assertEquals(3, IdKitProperties().acquisitionAttempts)
        assertEquals(java.time.Duration.ofSeconds(1), IdKitProperties().acquisitionRetryDelay)
        assertEquals(java.time.Duration.ofSeconds(5), IdKitProperties().backendOperationTimeout)
        assertEquals(java.time.Duration.ofSeconds(1), IdKitProperties().jdbc.clockSkewAllowance)
        assertEquals(null, IdKitProperties().workerId)
        assertEquals(null, IdKitProperties().heartbeatInterval)
        assertEquals(null, IdKitProperties().leaseNamespace)
        assertEquals(java.time.Duration.ofMillis(500), IdKitProperties().recovery.retryJitter)
        assertEquals(java.time.Duration.ofSeconds(30), IdKitProperties().recovery.maxRetryDelay)
        assertEquals(java.time.Duration.ZERO, IdKitProperties().startupJitter)
    }

    @Test
    fun `does not create a generator when backend is not configured`() {
        ApplicationContextRunner()
            .withConfiguration(
                AutoConfigurations.of(
                    JdbcIdKitAutoConfiguration::class.java,
                    RedisIdKitAutoConfiguration::class.java,
                ),
            )
            .run { context ->
                assertTrue(context.getBeansOfType(IdGenerator::class.java).isEmpty())
            }
    }

    @Test
    fun `creates local generators without a lease backend`() {
        listOf(
            "UUID_V7" to UuidV7IdGenerator::class.java,
            "ULID" to UlidIdGenerator::class.java,
            "NANOID" to NanoIdGenerator::class.java,
        ).forEach { (type, expected) ->
            ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(LocalIdKitAutoConfiguration::class.java))
                .withPropertyValues("idkit.generator.type=$type")
                .run { context ->
                    assertEquals(expected, context.getBean(IdGenerator::class.java)::class.java)
                }
        }
    }

    @Test
    fun `creates a custom flake layout from properties`() {
        val properties = IdKitProperties().apply {
            generator.type = IdKitProperties.Type.FLAKE
            generator.timestampBits = 42
            generator.datacenterIdBits = 4
            generator.workerIdBits = 6
        }
        val lease = object : WorkerIdLease {
            override val workerId = 3
            override val datacenterId = 2
            override fun close() = Unit
        }

        val generator = IdKitGeneratorFactory.create(lease, properties)

        assertTrue(generator is FlakeIdGenerator)
        assertTrue((generator as FlakeIdGenerator).sequenceBits == 11)
    }

    @Test
    fun `rejects an invalid flake layout before backend acquisition`() {
        val properties = IdKitProperties().apply {
            generator.type = IdKitProperties.Type.FLAKE
            generator.workerIdBits = 32
        }

        assertThrows<IllegalArgumentException> {
            IdKitGeneratorFactory.validate(properties)
        }
    }

    @Test
    fun `rejects lease-less generator types before backend acquisition`() {
        listOf(IdKitProperties.Type.UUID_V7, IdKitProperties.Type.ULID, IdKitProperties.Type.NANOID).forEach { type ->
            val properties = IdKitProperties().apply { generator.type = type }
            val ex = assertThrows<IllegalArgumentException> { IdKitGeneratorFactory.validate(properties) }
            assertTrue(ex.message!!.contains("does not use a worker lease"), ex.message)
        }
    }

    @Test
    fun `fixed worker id is optional`() {
        val properties = IdKitProperties().apply {
            workerCount = 4
            workerId = 3
        }

        assertEquals(3, properties.workerId)
        assertTrue(properties.workerId!! in 0 until properties.workerCount)
    }

    @Test
    fun `does not replace a user supplied health indicator`() {
        val custom = HealthIndicator { org.springframework.boot.health.contributor.Health.unknown().build() }
        ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(IdKitHealthAutoConfiguration::class.java))
            .withBean(WorkerIdLease::class.java, Supplier {
                object : WorkerIdLease {
                override val workerId = 1
                override val datacenterId = 2
                override fun close() = Unit
                }
            })
            .withBean("idKitHealthIndicator", HealthIndicator::class.java, Supplier { custom })
            .withPropertyValues("idkit.health.enabled=true")
            .run { context ->
                assertTrue(context.getBean(HealthIndicator::class.java) === custom)
            }
    }

    @Test
    fun `health exposes recovery details while recovery is in progress`() {
        val lease = object : WorkerIdLease {
            override val workerId = 1
            override val datacenterId = 2
            override val isValid = false
            override fun close() = Unit
        }
        val status = object : LeaseRecoveryStatus {
            override val currentLease = lease
            override val isRecovering = true
            override val lastRecoveryFailure = IllegalStateException("backend unavailable")
            override val recoveryAttempts = 3L
            override val recoveryFailures = 2L
        }

        ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(IdKitHealthAutoConfiguration::class.java))
            .withBean(WorkerIdLease::class.java, Supplier { lease })
            .withBean(LeaseRecoveryStatus::class.java, Supplier { status })
            .withPropertyValues("idkit.health.enabled=true")
            .run { context ->
                val health = context.getBean(HealthIndicator::class.java).health()!!
                assertEquals("DOWN", health.status.code)
                assertEquals("worker identity lease recovery is in progress", health.details["reason"])
                assertEquals(3L, health.details["recoveryAttempts"])
                assertEquals(2L, health.details["recoveryFailures"])
                assertEquals("backend unavailable", health.details["lastRecoveryFailure"])
            }
    }

    private fun flake(configure: IdKitProperties.() -> Unit) = IdKitProperties().apply {
        generator.type = IdKitProperties.Type.FLAKE
        configure()
    }

    @Test
    fun `each invalid flake layout setting is rejected with a message naming it`() {
        val cases = listOf<Pair<String, IdKitProperties.() -> Unit>>(
            "idkit.generator.timestamp-bits must be > 0" to { generator.timestampBits = 0 },
            "idkit.generator.timestamp-divisor must be > 0" to { generator.timestampDivisor = 0 },
            "idkit.generator.datacenter-id-bits must be between 1 and 5" to { generator.datacenterIdBits = 0 },
            "idkit.generator.datacenter-id-bits must be between 1 and 5" to { generator.datacenterIdBits = 6 },
            "idkit.generator.worker-id-bits must be between 1 and 31" to { generator.workerIdBits = 0 },
            "idkit.generator.worker-id-bits must be between 1 and 31" to { generator.workerIdBits = 32 },
            "idkit.generator bit layout must leave at least one bit for the sequence" to {
                generator.timestampBits = 53; generator.datacenterIdBits = 5; generator.workerIdBits = 5
            },
            "idkit.worker-count exceeds the configured worker-id capacity" to { generator.workerIdBits = 3; workerCount = 9 },
            "idkit.datacenter-id exceeds the configured datacenter-id capacity" to { generator.datacenterIdBits = 2; datacenterId = 4 },
        )
        for ((message, configure) in cases) {
            assertEquals(message, assertThrows<IllegalArgumentException> { IdKitGeneratorFactory.validate(flake(configure)) }.message)
        }
    }

    @Test
    fun `flake layout boundaries are accepted`() {
        IdKitGeneratorFactory.validate(flake { generator.timestampBits = 52; generator.datacenterIdBits = 5; generator.workerIdBits = 5 }) // 1 sequence bit
        IdKitGeneratorFactory.validate(flake { generator.datacenterIdBits = 1; generator.workerIdBits = 1; workerCount = 2; datacenterId = 1 })
        IdKitGeneratorFactory.validate(flake { generator.timestampBits = 1; generator.workerIdBits = 31; workerCount = Int.MAX_VALUE })
        IdKitGeneratorFactory.validate(flake { generator.workerIdBits = 3; workerCount = 8; generator.datacenterIdBits = 2; datacenterId = 3 })
    }

    @Test
    fun `snowflake ignores the flake bit settings and uses its fixed 5-bit capacities`() {
        val snowflake = IdKitProperties().apply {
            generator.workerIdBits = 99 // ignored for SNOWFLAKE
            generator.timestampBits = 0
            workerCount = 32
            datacenterId = 31
        }
        IdKitGeneratorFactory.validate(snowflake)
        assertEquals(
            "idkit.worker-count exceeds the configured worker-id capacity",
            assertThrows<IllegalArgumentException> { IdKitGeneratorFactory.validate(snowflake.apply { workerCount = 33 }) }.message,
        )
        assertEquals(
            "idkit.datacenter-id exceeds the configured datacenter-id capacity",
            assertThrows<IllegalArgumentException> {
                IdKitGeneratorFactory.validate(snowflake.apply { workerCount = 32; datacenterId = 32 })
            }.message,
        )
    }

    @Test
    fun `the factory refuses lease-less generator types`() {
        val lease = object : WorkerIdLease {
            override val workerId = 0
            override val datacenterId = 0
            override fun close() = Unit
        }
        val failure = assertThrows<IllegalStateException> {
            IdKitGeneratorFactory.create(lease, IdKitProperties().apply { generator.type = IdKitProperties.Type.ULID })
        }
        assertEquals("Generator type ULID does not use a worker lease", failure.message)
    }

    private fun health(lease: WorkerIdLease, status: LeaseRecoveryStatus? = null): org.springframework.boot.health.contributor.Health {
        var health: org.springframework.boot.health.contributor.Health? = null
        ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(IdKitHealthAutoConfiguration::class.java))
            .withBean(WorkerIdLease::class.java, Supplier { lease })
            .let { runner -> if (status != null) runner.withBean(LeaseRecoveryStatus::class.java, Supplier { status }) else runner }
            .run { context -> health = context.getBean(HealthIndicator::class.java).health() }
        return checkNotNull(health)
    }

    private fun lease(valid: Boolean = true, ttl: Long? = null, token: Long = 0) = object : WorkerIdLease {
        override val workerId = 4
        override val datacenterId = 1
        override val fencingToken = token
        override val isValid = valid
        override val remainingTtlMillis = ttl
        override fun close() = Unit
    }

    @Test
    fun `a valid lease without recovery reports UP with its identity and ttl only`() {
        val health = health(lease(ttl = 1_500, token = 7))
        assertEquals("UP", health.status.code)
        // Explicit <String, Any>: otherwise the Long values make Kotlin type 4 and 1 as Long too.
        assertEquals(mapOf<String, Any>("workerId" to 4, "datacenterId" to 1, "fencingToken" to 7L, "remainingTtlMillis" to 1_500L), health.details)
    }

    @Test
    fun `a lease whose backend cannot expose a ttl stays UP`() {
        val health = health(lease(ttl = null))
        assertEquals("UP", health.status.code)
        assertTrue("remainingTtlMillis" !in health.details)
    }

    @Test
    fun `an invalid lease without recovery reports DOWN as no longer valid`() {
        val health = health(lease(valid = false, ttl = 1_000))
        assertEquals("DOWN", health.status.code)
        assertEquals(mapOf("workerId" to 4, "datacenterId" to 1, "reason" to "worker identity lease is no longer valid"), health.details)
    }

    @Test
    fun `a valid lease whose ttl ran out reports DOWN as elapsed`() {
        for (ttl in listOf(0L, -5L)) {
            val health = health(lease(ttl = ttl))
            assertEquals("DOWN", health.status.code, "ttl=$ttl")
            assertEquals("worker identity lease TTL has elapsed", health.details["reason"])
        }
    }

    @Test
    fun `health follows the recovered lease and reports recovery counters while UP`() {
        val replaced = lease(valid = false)
        val current = lease(ttl = 2_000, token = 9)
        val status = object : LeaseRecoveryStatus {
            override val currentLease = current
            override val isRecovering = false
            override val lastRecoveryFailure: Throwable? = null
            override val recoveryAttempts = 2L
            override val recoveryFailures = 1L
        }
        val health = health(replaced, status)
        assertEquals("UP", health.status.code, "the recovered lease is what counts, not the original bean")
        assertEquals(9L, health.details["fencingToken"])
        assertEquals(false, health.details["recovering"])
        assertEquals(2L, health.details["recoveryAttempts"])
        assertEquals(1L, health.details["recoveryFailures"])
        assertTrue("lastRecoveryFailure" !in health.details, "no failure, no detail")
    }

    @Test
    fun `a DOWN lease that is not recovering keeps the recovery counters and last failure`() {
        val status = object : LeaseRecoveryStatus {
            override val currentLease = lease(valid = false)
            override val isRecovering = false
            override val lastRecoveryFailure: Throwable = IllegalStateException("redis down")
            override val recoveryAttempts = 5L
            override val recoveryFailures = 5L
        }
        val health = health(lease(), status)
        assertEquals("DOWN", health.status.code)
        assertEquals("worker identity lease is no longer valid", health.details["reason"])
        assertEquals(5L, health.details["recoveryFailures"])
        assertEquals("redis down", health.details["lastRecoveryFailure"])
    }

    @Test
    fun `redis metrics follow idkit metrics enabled and the configured prefix`() {
        val registry = io.micrometer.core.instrument.simple.SimpleMeterRegistry()
        val configuration = RedisMicrometerIdKitAutoConfiguration()

        val disabled = IdKitProperties().apply { metrics.enabled = false }
        assertTrue(configuration.redisLeaseMetrics(registry, disabled) === io.github.dornol.idkit.redis.NoopRedisLeaseMetrics)
        assertTrue(configuration.leaseRecoveryMetrics(registry, disabled) === io.github.dornol.idkit.worker.NoopLeaseRecoveryMetrics)
        assertTrue(registry.meters.isEmpty(), "disabled metrics register nothing")

        val enabled = IdKitProperties().apply { metrics.prefix = "app.ids" }
        configuration.redisLeaseMetrics(registry, enabled).acquired()
        configuration.leaseRecoveryMetrics(registry, enabled).recoveryAttempted()
        assertEquals(1.0, registry.counter("app.ids.redis.lease.acquired").count())
        assertEquals(1.0, registry.counter("app.ids.recovery.attempted").count())
    }
}

