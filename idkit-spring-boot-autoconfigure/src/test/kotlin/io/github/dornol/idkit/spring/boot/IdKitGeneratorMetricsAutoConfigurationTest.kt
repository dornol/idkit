package io.github.dornol.idkit.spring.boot

import io.github.dornol.idkit.IdGenerator
import io.github.dornol.idkit.IdGeneratorListener
import io.github.dornol.idkit.flake.FlakeIdGenerator
import io.github.dornol.idkit.jdbc.JdbcLeaseMetrics
import io.github.dornol.idkit.jdbc.MicrometerJdbcLeaseMetrics
import io.github.dornol.idkit.redis.MicrometerRedisLeaseMetrics
import io.github.dornol.idkit.redis.RedisLeaseMetrics
import io.github.dornol.idkit.testing.TestClock
import io.github.dornol.idkit.ulid.UlidIdGenerator
import io.github.dornol.idkit.uuidv7.UuidV7IdGenerator
import io.github.dornol.idkit.worker.LeaseRecoveryMetrics
import io.github.dornol.idkit.worker.RecoveringLeasedIdGenerator
import io.github.dornol.idkit.worker.WorkerIdLease
import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.core.instrument.Tags
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import org.h2.jdbcx.JdbcDataSource
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.boot.autoconfigure.AutoConfigurations
import org.springframework.boot.micrometer.metrics.autoconfigure.CompositeMeterRegistryAutoConfiguration
import org.springframework.boot.micrometer.metrics.autoconfigure.MetricsAutoConfiguration
import org.springframework.boot.micrometer.metrics.autoconfigure.export.simple.SimpleMetricsExportAutoConfiguration
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import java.util.UUID
import java.util.function.Supplier
import javax.sql.DataSource

class IdKitGeneratorMetricsAutoConfigurationTest {

    /** Spring Boot's own metrics auto-configurations, so ordering is exercised as in a real application. */
    private val bootMetrics = arrayOf(
        MetricsAutoConfiguration::class.java,
        CompositeMeterRegistryAutoConfiguration::class.java,
        SimpleMetricsExportAutoConfiguration::class.java,
    )

    private fun runner(vararg idkit: Class<*>) = ApplicationContextRunner()
        .withConfiguration(AutoConfigurations.of(*idkit, *bootMetrics))

    private fun localRunner() = runner(LocalIdKitAutoConfiguration::class.java, IdKitGeneratorMetricsAutoConfiguration::class.java)

    private fun listenerOf(generator: Any): IdGeneratorListener {
        var type: Class<*>? = generator.javaClass
        while (type != null) {
            type.declaredFields.firstOrNull { it.name == "listener" }?.let {
                it.isAccessible = true
                return it.get(generator) as IdGeneratorListener
            }
            type = type.superclass
        }
        error("${generator.javaClass} has no listener field")
    }

    // --- MicrometerIdGeneratorListener -----------------------------------------------------------

    @Test
    fun `listener registers every meter at zero with the given prefix and tags`() {
        val registry = SimpleMeterRegistry()
        MicrometerIdGeneratorListener(registry, "custom.gen", Tags.of("type", "flake"))

        val names = registry.meters.map { it.id.name }.toSet()
        assertEquals(
            setOf(
                "custom.gen.clock.regressions",
                "custom.gen.clock.regression.drift",
                "custom.gen.sequence.overflows",
                "custom.gen.counter.borrows",
            ),
            names,
        )
        assertTrue(registry.meters.all { it.id.getTag("type") == "flake" })
        assertEquals(0.0, registry.get("custom.gen.clock.regressions").counter().count())
        assertEquals("milliseconds", registry.get("custom.gen.clock.regression.drift").summary().id.baseUnit)
    }

    @Test
    fun `listener counts each event and records the regression drift`() {
        val registry = SimpleMeterRegistry()
        val listener = MicrometerIdGeneratorListener(registry)

        listener.onClockRegression(7)
        listener.onClockRegression(3)
        listener.onSequenceOverflow()
        listener.onCounterBorrow()
        listener.onCounterBorrow()

        assertEquals(2.0, registry.get("idkit.generator.clock.regressions").counter().count())
        val drift = registry.get("idkit.generator.clock.regression.drift").summary()
        assertEquals(2L, drift.count())
        assertEquals(10.0, drift.totalAmount())
        assertEquals(7.0, drift.max())
        assertEquals(1.0, registry.get("idkit.generator.sequence.overflows").counter().count())
        assertEquals(2.0, registry.get("idkit.generator.counter.borrows").counter().count())
    }

    @Test
    fun `a real generator reports its clock regression through the listener`() {
        val registry = SimpleMeterRegistry()
        val clock = TestClock(10_000)
        val generator = UlidIdGenerator(clock = clock, listener = MicrometerIdGeneratorListener(registry))

        generator.nextId()
        clock.set(9_995)
        generator.nextId()

        assertEquals(1.0, registry.get("idkit.generator.clock.regressions").counter().count())
        assertEquals(5.0, registry.get("idkit.generator.clock.regression.drift").summary().totalAmount())
    }

    // --- auto-configuration ----------------------------------------------------------------------

    @Test
    fun `local UUID v7 and ULID generators publish tagged meters to Boot's registry`() {
        listOf(
            "UUID_V7" to UuidV7IdGenerator::class.java,
            "ULID" to UlidIdGenerator::class.java,
        ).forEach { (type, expected) ->
            localRunner()
                .withPropertyValues("idkit.generator.type=$type")
                .run { context ->
                    val listener = context.getBean(IdGeneratorListener::class.java)
                    assertInstanceOf(MicrometerIdGeneratorListener::class.java, listener)
                    val generator = context.getBean(IdGenerator::class.java)
                    assertEquals(expected, generator.javaClass)
                    assertSame(listener, listenerOf(generator), "$type generator must use the Micrometer listener")
                    val counter = context.getBean(MeterRegistry::class.java)
                        .find("idkit.generator.clock.regressions").tag("type", type.lowercase()).counter()
                    assertNotNull(counter, "$type must register its meters in Boot's MeterRegistry")
                }
        }
    }

    @Test
    fun `generator-prefix renames the generator meters`() {
        localRunner()
            .withPropertyValues("idkit.generator.type=ULID", "idkit.metrics.generator-prefix=app.ids")
            .run { context ->
                val registry = context.getBean(MeterRegistry::class.java)
                assertNotNull(registry.find("app.ids.clock.regressions").counter())
                assertNull(registry.find("idkit.generator.clock.regressions").counter())
            }
    }

    @Test
    fun `metrics disabled leaves generators on the no-op listener`() {
        localRunner()
            .withPropertyValues("idkit.generator.type=UUID_V7", "idkit.metrics.enabled=false")
            .run { context ->
                assertFalse(context.containsBean("idKitGeneratorListener"))
                assertSame(IdGeneratorListener.NOOP, listenerOf(context.getBean(IdGenerator::class.java)))
                assertNull(context.getBean(MeterRegistry::class.java).find("idkit.generator.clock.regressions").counter())
            }
    }

    @Test
    fun `no listener without an event reporting idkit generator`() {
        // Default type (SNOWFLAKE) without a backend creates no generator; NanoID reports no events.
        listOf(emptyArray(), arrayOf("idkit.generator.type=NANOID")).forEach { properties ->
            localRunner()
                .withPropertyValues(*properties)
                .run { context ->
                    assertTrue(context.getBeansOfType(IdGeneratorListener::class.java).isEmpty(), properties.joinToString())
                    assertNull(context.getBean(MeterRegistry::class.java).find("idkit.generator.clock.regressions").counter())
                }
        }
    }

    @Test
    fun `no listener without a MeterRegistry`() {
        ApplicationContextRunner()
            .withConfiguration(
                AutoConfigurations.of(LocalIdKitAutoConfiguration::class.java, IdKitGeneratorMetricsAutoConfiguration::class.java),
            )
            .withPropertyValues("idkit.generator.type=ULID")
            .run { context ->
                assertTrue(context.getBeansOfType(IdGeneratorListener::class.java).isEmpty())
                assertSame(IdGeneratorListener.NOOP, listenerOf(context.getBean(IdGenerator::class.java)))
            }
    }

    @Test
    fun `an application listener replaces the Micrometer listener`() {
        val custom = object : IdGeneratorListener {}
        localRunner()
            .withPropertyValues("idkit.generator.type=UUID_V7")
            .withBean(IdGeneratorListener::class.java, Supplier { custom })
            .run { context ->
                assertSame(custom, context.getBean(IdGeneratorListener::class.java))
                assertSame(custom, listenerOf(context.getBean(IdGenerator::class.java)))
                assertNull(context.getBean(MeterRegistry::class.java).find("idkit.generator.clock.regressions").counter())
            }
    }

    @Test
    fun `an application listener also works without Micrometer metrics`() {
        val custom = object : IdGeneratorListener {}
        ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(LocalIdKitAutoConfiguration::class.java))
            .withPropertyValues("idkit.generator.type=ULID")
            .withBean(IdGeneratorListener::class.java, Supplier { custom })
            .run { context -> assertSame(custom, listenerOf(context.getBean(IdGenerator::class.java))) }
    }

    @Test
    fun `several listener beans fall back to the no-op listener`() {
        ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(LocalIdKitAutoConfiguration::class.java))
            .withPropertyValues("idkit.generator.type=ULID")
            .withBean("first", IdGeneratorListener::class.java, Supplier { object : IdGeneratorListener {} })
            .withBean("second", IdGeneratorListener::class.java, Supplier { object : IdGeneratorListener {} })
            .run { context -> assertSame(IdGeneratorListener.NOOP, listenerOf(context.getBean(IdGenerator::class.java))) }
    }

    @Test
    fun `factory passes the listener to Snowflake and Flake generators`() {
        val lease = object : WorkerIdLease {
            override val workerId = 1
            override val datacenterId = 0
            override fun close() = Unit
        }
        val listener = object : IdGeneratorListener {}
        IdKitProperties.Type.entries.filter { it == IdKitProperties.Type.SNOWFLAKE || it == IdKitProperties.Type.FLAKE }
            .forEach { type ->
                val properties = IdKitProperties().apply { generator.type = type }
                assertSame(listener, listenerOf(IdKitGeneratorFactory.create(lease, properties, listener)), type.name)
                assertSame(IdGeneratorListener.NOOP, listenerOf(IdKitGeneratorFactory.create(lease, properties)), type.name)
            }
    }

    @Test
    fun `JDBC leased generator and its recovery factory use the Micrometer listener`() {
        val dataSource = JdbcDataSource().apply {
            setURL("jdbc:h2:mem:${UUID.randomUUID()};MODE=PostgreSQL;DB_CLOSE_DELAY=-1")
        }
        runner(
            JdbcIdKitAutoConfiguration::class.java,
            JdbcMicrometerIdKitAutoConfiguration::class.java,
            IdKitGeneratorMetricsAutoConfiguration::class.java,
        )
            .withBean(DataSource::class.java, Supplier { dataSource })
            .withPropertyValues(
                "idkit.backend=jdbc",
                "idkit.jdbc.auto-initialize=true",
                "idkit.worker-count=2",
                "idkit.generator.type=FLAKE",
                "idkit.generator.timestamp-bits=42",
                "idkit.generator.datacenter-id-bits=4",
                "idkit.generator.worker-id-bits=6",
            )
            .run { context ->
                assertNull(context.startupFailure, { context.startupFailure.toString() })
                val listener = context.getBean(IdGeneratorListener::class.java)
                assertInstanceOf(MicrometerIdGeneratorListener::class.java, listener)
                val generator = context.getBean(IdGenerator::class.java)
                assertInstanceOf(RecoveringLeasedIdGenerator::class.java, generator)
                fun field(name: String): Any = RecoveringLeasedIdGenerator::class.java.getDeclaredField(name)
                    .apply { isAccessible = true }.get(generator)
                val initial = (field("generatorsByIdentity") as Map<*, *>).values.single()!!
                assertInstanceOf(FlakeIdGenerator::class.java, initial)
                assertSame(listener, listenerOf(initial), "initial generator")
                @Suppress("UNCHECKED_CAST")
                val recoveryFactory = field("generatorFactory") as (WorkerIdLease) -> IdGenerator<Long>
                val recovered = recoveryFactory(object : WorkerIdLease {
                    override val workerId = 1
                    override val datacenterId = 0
                    override fun close() = Unit
                })
                assertSame(listener, listenerOf(recovered), "generator built after lease recovery")
                assertTrue((generator.nextId() as Long) > 0)
                val registry = context.getBean(MeterRegistry::class.java)
                assertNotNull(registry.find("idkit.generator.clock.regressions").tag("type", "flake").counter())
                // The lease metrics are wired to Boot's registry too (ordering after Boot's metrics).
                assertInstanceOf(MicrometerJdbcLeaseMetrics::class.java, context.getBean(JdbcLeaseMetrics::class.java))
                assertInstanceOf(MicrometerLeaseRecoveryMetrics::class.java, context.getBean(LeaseRecoveryMetrics::class.java))
            }
    }

    @Test
    fun `lease metrics auto-configurations run after Boot creates its MeterRegistry`() {
        runner(JdbcMicrometerIdKitAutoConfiguration::class.java)
            .withPropertyValues("idkit.backend=jdbc")
            .withBean(IdKitProperties::class.java, Supplier { IdKitProperties() })
            .run { context ->
                assertInstanceOf(MicrometerJdbcLeaseMetrics::class.java, context.getBean(JdbcLeaseMetrics::class.java))
            }
        runner(RedisMicrometerIdKitAutoConfiguration::class.java)
            .withPropertyValues("idkit.backend=redis")
            .withBean(IdKitProperties::class.java, Supplier { IdKitProperties() })
            .run { context ->
                assertInstanceOf(MicrometerRedisLeaseMetrics::class.java, context.getBean(RedisLeaseMetrics::class.java))
            }
    }
}
