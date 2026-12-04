package io.github.dornol.idkit.spring.boot

import io.github.dornol.idkit.IdGenerator
import io.github.dornol.idkit.r2dbc.NoopR2dbcLeaseMetrics
import io.github.dornol.idkit.r2dbc.R2dbcLeaseMetrics
import io.github.dornol.idkit.r2dbc.R2dbcWorkerIdLeaseStore
import io.github.dornol.idkit.worker.LeaseRecoveryStatus
import io.github.dornol.idkit.worker.LeasedIdGenerator
import io.github.dornol.idkit.worker.RecoveringLeasedIdGenerator
import io.github.dornol.idkit.worker.WorkerIdLease
import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import io.r2dbc.spi.Connection
import io.r2dbc.spi.ConnectionFactories
import io.r2dbc.spi.ConnectionFactory
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.springframework.boot.autoconfigure.AutoConfigurations
import org.springframework.boot.health.contributor.HealthIndicator
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import reactor.core.publisher.Flux
import reactor.core.publisher.Mono
import java.time.Duration
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import java.util.function.Supplier

class R2dbcIdKitAutoConfigurationTest {

    /** A private in-memory H2 database in PostgreSQL mode, so the PostgreSQL dialect runs as-is. */
    private fun h2(): ConnectionFactory = ConnectionFactories.get(
        "r2dbc:h2:mem:///idkit_r2dbc_${UUID.randomUUID().toString().replace("-", "")}?options=DB_CLOSE_DELAY=-1;MODE=PostgreSQL",
    )

    private fun runner(factory: ConnectionFactory = h2()) = ApplicationContextRunner()
        .withConfiguration(
            AutoConfigurations.of(
                R2dbcIdKitAutoConfiguration::class.java,
                R2dbcMicrometerIdKitAutoConfiguration::class.java,
                JdbcIdKitAutoConfiguration::class.java,
                RedisIdKitAutoConfiguration::class.java,
                IdKitHealthAutoConfiguration::class.java,
                IdKitEndpointAutoConfiguration::class.java,
            ),
        )
        .withBean(ConnectionFactory::class.java, Supplier { factory })
        .withPropertyValues(
            "idkit.backend=r2dbc",
            "idkit.worker-count=4",
            "idkit.owner=r2dbc-test",
            "idkit.r2dbc.auto-initialize=true",
        )

    private fun count(factory: ConnectionFactory, sql: String): Long = Mono.usingWhen(
        Mono.from<Connection>(factory.create()),
        { connection ->
            Flux.from(connection.createStatement(sql).execute())
                .flatMap { result -> Flux.from(result.map { row, _ -> (row.get(0) as Number).toLong() }) }
                .next()
        },
        { connection -> connection.close() },
    ).block(Duration.ofSeconds(5))!!

    @Test
    fun `r2dbc backend creates the store, lease, generator, and health indicator`() {
        runner().withPropertyValues("idkit.r2dbc.validate-schema=true").run { context ->
            assertThat(context).hasNotFailed()
            assertThat(context).hasSingleBean(R2dbcWorkerIdLeaseStore::class.java)
            val generator = context.getBean(IdGenerator::class.java)
            assertThat(generator).isInstanceOf(RecoveringLeasedIdGenerator::class.java)
            val ids = List(1_000) { generator.nextId() as Long }
            assertThat(ids.toSet()).hasSize(1_000)
            assertThat(ids).isSorted()

            val lease = context.getBean(WorkerIdLease::class.java)
            assertThat(lease.isValid).isTrue()
            assertThat(lease.fencingToken).isEqualTo(1L)
            assertThat(context.getBean(HealthIndicator::class.java).health()!!.status.code).isEqualTo("UP")
            assertThat(context).hasSingleBean(IdKitEndpoint::class.java)
            assertThat(context.getBean(LeaseRecoveryStatus::class.java).currentLease?.workerId).isEqualTo(lease.workerId)
        }
    }

    @Test
    fun `the lease row is held while the context runs and released on close`() {
        val factory = h2()
        runner(factory).run { context ->
            assertThat(context).hasNotFailed()
            val store = context.getBean(R2dbcWorkerIdLeaseStore::class.java)
            val lease = context.getBean(WorkerIdLease::class.java)
            assertThat(store.inspect(lease.workerId, 0)!!.owner).isEqualTo("r2dbc-test")
        }
        assertThat(count(factory, "SELECT COUNT(*) FROM idkit_worker_lease WHERE owner_token IS NOT NULL")).isZero()
        assertThat(count(factory, "SELECT COUNT(*) FROM idkit_worker_lease")).isEqualTo(4L)
    }

    @Test
    fun `lease metrics reach the MeterRegistry`() {
        val registry = SimpleMeterRegistry()
        runner().withBean(MeterRegistry::class.java, Supplier { registry }).run { context ->
            assertThat(context).hasNotFailed()
            context.getBean(IdGenerator::class.java).nextId()
            val names = registry.meters.map { it.id.name }
            assertThat(names).contains("idkit.lease.r2dbc.lease.acquired", "idkit.lease.r2dbc.lease.active")
            assertThat(registry.counter("idkit.lease.r2dbc.lease.acquired").count()).isEqualTo(1.0)
        }
    }

    @Test
    fun `metrics can be disabled`() {
        val registry = SimpleMeterRegistry()
        runner()
            .withBean(MeterRegistry::class.java, Supplier { registry })
            .withPropertyValues("idkit.metrics.enabled=false")
            .run { context ->
                assertThat(context).hasNotFailed()
                assertThat(context.getBean(R2dbcLeaseMetrics::class.java)).isSameAs(NoopR2dbcLeaseMetrics)
                assertThat(registry.meters.map { it.id.name }).noneMatch { it.startsWith("idkit.lease.r2dbc") }
            }
    }

    @Test
    fun `an application R2dbcLeaseMetrics bean is used`() {
        val acquired = AtomicInteger()
        val custom = object : R2dbcLeaseMetrics {
            override fun acquired() { acquired.incrementAndGet() }
            override fun acquisitionFailed() = Unit
            override fun heartbeatSucceeded() = Unit
            override fun heartbeatFailed() = Unit
            override fun released() = Unit
            override fun activeLeases(count: Int) = Unit
        }
        runner().withBean(R2dbcLeaseMetrics::class.java, Supplier { custom }).run { context ->
            assertThat(context).hasNotFailed()
            assertThat(acquired.get()).isEqualTo(1)
        }
    }

    @Test
    fun `recovery can be disabled`() {
        runner().withPropertyValues("idkit.recovery.enabled=false").run { context ->
            assertThat(context.getBean(IdGenerator::class.java)).isInstanceOf(LeasedIdGenerator::class.java)
        }
    }

    @Test
    fun `lease-namespace suffixes the table name`() {
        val factory = h2()
        runner(factory).withPropertyValues("idkit.lease-namespace=orders").run { context ->
            assertThat(context).hasNotFailed()
        }
        assertThat(count(factory, "SELECT COUNT(*) FROM idkit_worker_lease_orders")).isEqualTo(4L)
    }

    @Test
    fun `connection-factory-bean-name picks the dedicated factory`() {
        val primary = h2()
        val dedicated = h2()
        runner(primary)
            .withBean("idkitConnectionFactory", ConnectionFactory::class.java, Supplier { dedicated })
            .withPropertyValues("idkit.r2dbc.connection-factory-bean-name=idkitConnectionFactory")
            .run { context ->
                assertThat(context).hasNotFailed()
                context.getBean(IdGenerator::class.java).nextId()
            }
        assertThat(count(dedicated, "SELECT COUNT(*) FROM idkit_worker_lease")).isEqualTo(4L)
        val primaryTables = count(
            primary,
            "SELECT COUNT(*) FROM INFORMATION_SCHEMA.TABLES WHERE LOWER(TABLE_NAME) = 'idkit_worker_lease'",
        )
        assertThat(primaryTables).isZero()
    }

    @Test
    fun `validate-schema without the table fails startup`() {
        runner()
            .withPropertyValues("idkit.r2dbc.auto-initialize=false", "idkit.r2dbc.validate-schema=true")
            .run { context -> assertThat(context).hasFailed() }
    }

    @Test
    fun `invalid r2dbc settings fail startup`() {
        runner().withPropertyValues("idkit.r2dbc.clock-skew-allowance=-1s").run { context ->
            assertThat(context).hasFailed()
            assertThat(context.startupFailure).rootCause().hasMessageContaining("idkit.r2dbc.clock-skew-allowance")
        }
        runner().withPropertyValues("idkit.r2dbc.connection-factory-bean-name= ").run { context ->
            assertThat(context).hasFailed()
        }
        runner().withPropertyValues("idkit.r2dbc.table-name=bad name").run { context ->
            assertThat(context).hasFailed()
        }
    }

    /**
     * The in-memory database speaks the PostgreSQL dialect only, so another dialect fails startup
     * with its own SQL in the error, which shows the property reached the store.
     */
    @ParameterizedTest
    @CsvSource(
        "MYSQL, ENGINE=InnoDB",
        "MARIADB, ENGINE=InnoDB",
        "MSSQL, OBJECT_ID",
        "ORACLE, EXECUTE IMMEDIATE",
    )
    fun `idkit r2dbc dialect selects the store's SQL`(dialect: String, dialectSql: String) {
        runner().withPropertyValues("idkit.r2dbc.dialect=$dialect").run { context ->
            assertThat(context).hasFailed()
            val messages = generateSequence(context.startupFailure) { it.cause }.mapNotNull { it.message }.joinToString(" | ")
            assertThat(messages).contains(dialectSql)
        }
    }

    @Test
    fun `no ConnectionFactory means no R2DBC lease`() {
        ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(R2dbcIdKitAutoConfiguration::class.java))
            .withPropertyValues("idkit.backend=r2dbc")
            .run { context ->
                assertThat(context).hasNotFailed()
                assertThat(context).doesNotHaveBean(R2dbcWorkerIdLeaseStore::class.java)
                assertThat(context).doesNotHaveBean(WorkerIdLease::class.java)
                assertThat(context).doesNotHaveBean(IdGenerator::class.java)
            }
    }

    @Test
    fun `other backends leave R2DBC inactive`() {
        runner().withPropertyValues("idkit.backend=jdbc").run { context ->
            assertThat(context).doesNotHaveBean(R2dbcWorkerIdLeaseStore::class.java)
        }
        ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(R2dbcIdKitAutoConfiguration::class.java))
            .withBean(ConnectionFactory::class.java, Supplier { h2() })
            .run { context -> assertThat(context).doesNotHaveBean(R2dbcWorkerIdLeaseStore::class.java) }
    }
}
