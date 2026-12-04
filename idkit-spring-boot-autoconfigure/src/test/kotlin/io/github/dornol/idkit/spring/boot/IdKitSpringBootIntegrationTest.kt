package io.github.dornol.idkit.spring.boot

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import io.github.dornol.idkit.IdGenerator
import io.github.dornol.idkit.jdbc.JdbcWorkerIdLeaseStore
import io.github.dornol.idkit.redis.RedisWorkerIdLeaseStore
import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.postgresql.ds.PGSimpleDataSource
import org.springframework.boot.health.contributor.HealthIndicator
import org.springframework.boot.autoconfigure.AutoConfigurations
import org.slf4j.LoggerFactory
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import org.testcontainers.DockerClientFactory
import org.testcontainers.containers.GenericContainer
import org.testcontainers.containers.wait.strategy.Wait
import org.testcontainers.utility.DockerImageName
import javax.sql.DataSource
import java.util.function.Supplier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class IdKitSpringBootIntegrationTest {
    private lateinit var postgres: GenericContainer<*>
    private lateinit var redis: GenericContainer<*>
    private lateinit var postgresDataSource: PGSimpleDataSource

    @BeforeAll
    fun startContainers() {
        val available = runCatching { DockerClientFactory.instance().isDockerAvailable }.getOrDefault(false)
        if (!available && System.getProperty("idkit.requireIntegrationTests").toBoolean()) {
            error("Docker is required for Spring Boot integration tests")
        }
        assumeTrue(available, "Docker is unavailable; skipping Spring Boot integration tests")

        postgres = GenericContainer(DockerImageName.parse("postgres:16-alpine"))
            .withEnv("POSTGRES_DB", "idkit")
            .withEnv("POSTGRES_USER", "idkit")
            .withEnv("POSTGRES_PASSWORD", "idkit")
            .withExposedPorts(5432)
            // The image starts a temporary server for initdb first, so the readiness line is
            // logged twice; only the second one means the real server accepts connections.
            .waitingFor(Wait.forLogMessage(".*database system is ready to accept connections.*", 2))
        postgres.start()

        postgresDataSource = PGSimpleDataSource().apply {
            setServerNames(arrayOf(postgres.host))
            portNumbers = intArrayOf(postgres.getMappedPort(5432))
            databaseName = "idkit"
            user = "idkit"
            password = "idkit"
        }

        redis = GenericContainer(DockerImageName.parse("redis:7-alpine"))
            .withExposedPorts(6379)
            // An open mapped port is not proof that Redis answers yet; wait for the server itself.
            .waitingFor(Wait.forLogMessage(".*Ready to accept connections.*", 1))
        redis.start()
    }

    @AfterAll
    fun stopContainers() {
        if (::postgres.isInitialized) postgres.stop()
        if (::redis.isInitialized) redis.stop()
    }

    @Test
    fun jdbcBackendCreatesGeneratorHealthAndMetrics() {
        val registry = SimpleMeterRegistry()
        ApplicationContextRunner()
            .withConfiguration(
                AutoConfigurations.of(
                    JdbcIdKitAutoConfiguration::class.java,
                    RedisIdKitAutoConfiguration::class.java,
                    JdbcMicrometerIdKitAutoConfiguration::class.java,
                    RedisMicrometerIdKitAutoConfiguration::class.java,
                    IdKitHealthAutoConfiguration::class.java,
                ),
            )
            .withBean(DataSource::class.java, Supplier { postgresDataSource })
            .withBean(MeterRegistry::class.java, Supplier { registry })
            .withPropertyValues(
                "idkit.backend=jdbc",
                "idkit.lease-namespace=springjdbc",
                "idkit.worker-count=4",
                "idkit.owner=spring-jdbc-test",
                "idkit.jdbc.auto-initialize=true",
                "idkit.jdbc.validate-schema=true",
                "idkit.jdbc.table-name=idkit_spring_jdbc_lease",
            )
            .run { context ->
                assertTrue(context.getBean(IdGenerator::class.java).nextId() is Long)
                assertNotNull(context.getBean(JdbcWorkerIdLeaseStore::class.java))
                assertTrue(context.getBeansOfType(RedisWorkerIdLeaseStore::class.java).isEmpty())
                assertNotNull(context.getBean(HealthIndicator::class.java))
                assertTrue(registry.meters.any { it.id.name == "idkit.lease.jdbc.lease.acquired" }, registry.meters.map { it.id.name }.toString())

                val lease = context.getBean(io.github.dornol.idkit.worker.WorkerIdLease::class.java)
                assertTrue(lease.isValid)
                lease.close()
                assertEquals("DOWN", context.getBean(HealthIndicator::class.java).health()!!.status.code)
            }
    }

    @Test
    fun r2dbcBackendCreatesGeneratorHealthAndMetricsOnPostgres() {
        val registry = SimpleMeterRegistry()
        val connectionFactory = io.r2dbc.spi.ConnectionFactories.get(
            "r2dbc:postgresql://idkit:idkit@${postgres.host}:${postgres.getMappedPort(5432)}/idkit",
        )
        ApplicationContextRunner()
            .withConfiguration(
                AutoConfigurations.of(
                    JdbcIdKitAutoConfiguration::class.java,
                    RedisIdKitAutoConfiguration::class.java,
                    R2dbcIdKitAutoConfiguration::class.java,
                    R2dbcMicrometerIdKitAutoConfiguration::class.java,
                    IdKitHealthAutoConfiguration::class.java,
                ),
            )
            .withBean(io.r2dbc.spi.ConnectionFactory::class.java, Supplier { connectionFactory })
            .withBean(DataSource::class.java, Supplier { postgresDataSource })
            .withBean(MeterRegistry::class.java, Supplier { registry })
            .withPropertyValues(
                "idkit.backend=r2dbc",
                "idkit.lease-namespace=springr2dbc",
                "idkit.worker-count=4",
                "idkit.owner=spring-r2dbc-test",
                "idkit.r2dbc.auto-initialize=true",
                "idkit.r2dbc.validate-schema=true",
                "idkit.heartbeat-interval=200ms",
                "idkit.lease-ttl=1s",
            )
            .run { context ->
                assertTrue(context.getBean(IdGenerator::class.java).nextId() is Long)
                assertNotNull(context.getBean(io.github.dornol.idkit.r2dbc.R2dbcWorkerIdLeaseStore::class.java))
                assertTrue(context.getBeansOfType(JdbcWorkerIdLeaseStore::class.java).isEmpty())
                assertTrue(registry.meters.any { it.id.name == "idkit.lease.r2dbc.lease.acquired" }, registry.meters.map { it.id.name }.toString())

                val lease = context.getBean(io.github.dornol.idkit.worker.WorkerIdLease::class.java)
                // Outlive the 1s TTL several times over: the heartbeat must keep renewing.
                Thread.sleep(2_500)
                assertTrue(lease.isValid)
                assertTrue(registry.counter("idkit.lease.r2dbc.lease.heartbeat.succeeded").count() >= 5)
                assertEquals("UP", context.getBean(HealthIndicator::class.java).health()!!.status.code)
                lease.close()
                assertEquals("DOWN", context.getBean(HealthIndicator::class.java).health()!!.status.code)
            }
    }

    @Test
    fun redisBackendCreatesGeneratorAndJdbcStaysInactive() {
        val registry = SimpleMeterRegistry()
        val uri = "redis://${redis.host}:${redis.getMappedPort(6379)}"
        ApplicationContextRunner()
            .withConfiguration(
                AutoConfigurations.of(
                    JdbcIdKitAutoConfiguration::class.java,
                    RedisIdKitAutoConfiguration::class.java,
                    JdbcMicrometerIdKitAutoConfiguration::class.java,
                    RedisMicrometerIdKitAutoConfiguration::class.java,
                    IdKitHealthAutoConfiguration::class.java,
                ),
            )
            .withBean(MeterRegistry::class.java, Supplier { registry })
            .withPropertyValues(
                "idkit.backend=redis",
                "idkit.lease-namespace=springredis",
                "idkit.worker-count=4",
                "idkit.worker-id=2",
                "idkit.owner=spring-redis-test",
                "idkit.redis.uri=$uri",
                "idkit.redis.key-prefix=test:idkit:spring",
            )
            .run { context ->
                assertTrue(context.getBean(IdGenerator::class.java).nextId() is Long)
                assertNotNull(context.getBean(RedisWorkerIdLeaseStore::class.java))
                assertTrue(context.getBeansOfType(JdbcWorkerIdLeaseStore::class.java).isEmpty())
                assertTrue(registry.meters.any { it.id.name == "idkit.lease.redis.lease.acquired" }, registry.meters.map { it.id.name }.toString())
                assertNotNull(context.getBean(HealthIndicator::class.java))
                assertEquals(2, context.getBean(io.github.dornol.idkit.worker.WorkerIdLease::class.java).workerId)
            }
    }

    @Test
    fun redisBackendWithoutWorkerIdTakesTheFirstFreeWorkerAndFailsWhenNoneIsLeft() {
        val uri = "redis://${redis.host}:${redis.getMappedPort(6379)}"
        val runner = ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(RedisIdKitAutoConfiguration::class.java))
            .withPropertyValues(
                "idkit.backend=redis",
                "idkit.worker-count=2",
                "idkit.owner=spring-redis-any",
                "idkit.redis.uri=$uri",
                "idkit.redis.key-prefix=test:idkit:any-worker",
                "idkit.acquisition-attempts=2",
                "idkit.acquisition-retry-delay=0ms",
            )
        runner.run { first ->
            assertEquals(0, first.getBean(io.github.dornol.idkit.worker.WorkerIdLease::class.java).workerId)
            runner.run { second ->
                assertEquals(1, second.getBean(io.github.dornol.idkit.worker.WorkerIdLease::class.java).workerId)
                runner.run { third ->
                    val failure = checkNotNull(third.startupFailure) { "a third context must not find a free worker" }
                    var root: Throwable = failure
                    while (root.cause != null) root = root.cause!!
                    assertTrue(root.message!!.contains("No worker identity is available"), root.toString())
                }
            }
        }
        // Closing the contexts released both workers.
        runner.run { again -> assertEquals(0, again.getBean(io.github.dornol.idkit.worker.WorkerIdLease::class.java).workerId) }
    }

    @Test
    fun metricsAndHealthCanBeDisabled() {
        ApplicationContextRunner()
            .withConfiguration(
                AutoConfigurations.of(
                    JdbcIdKitAutoConfiguration::class.java,
                    JdbcMicrometerIdKitAutoConfiguration::class.java,
                    IdKitHealthAutoConfiguration::class.java,
                ),
            )
            .withBean(DataSource::class.java, Supplier { postgresDataSource })
            .withBean(MeterRegistry::class.java, Supplier { SimpleMeterRegistry() })
            .withPropertyValues(
                "idkit.backend=jdbc",
                "idkit.worker-count=2",
                "idkit.owner=spring-disabled-test",
                "idkit.jdbc.auto-initialize=true",
                "idkit.jdbc.table-name=idkit_spring_disabled_lease",
                "idkit.metrics.enabled=false",
                "idkit.health.enabled=false",
                "idkit.recovery.enabled=false",
            )
            .run { context ->
                assertTrue(context.getBean(IdGenerator::class.java).nextId() is Long)
                assertTrue(context.getBeansOfType(HealthIndicator::class.java).isEmpty())
                assertTrue(context.getBeansOfType(io.github.dornol.idkit.worker.LeaseRecoveryStatus::class.java).isEmpty())
            }
    }

    @Test
    fun jdbcSpringContextRecoversLeaseAndHealthAfterOwnershipLoss() {
        val registry = SimpleMeterRegistry()
        val tableName = "idkit_spring_recovery_lease"
        val errors = captureErrors(JdbcIdKitAutoConfiguration::class.java)
        try {
            ApplicationContextRunner()
                .withConfiguration(
                    AutoConfigurations.of(
                        JdbcIdKitAutoConfiguration::class.java,
                        JdbcMicrometerIdKitAutoConfiguration::class.java,
                        IdKitHealthAutoConfiguration::class.java,
                    ),
                )
                .withBean(DataSource::class.java, Supplier { postgresDataSource })
                .withBean(MeterRegistry::class.java, Supplier { registry })
                .withPropertyValues(
                    "idkit.backend=jdbc",
                    "idkit.worker-count=2",
                    "idkit.owner=spring-recovery-test",
                    "idkit.lease-ttl=2s",
                    "idkit.recovery.retry-delay=500ms",
                    "idkit.jdbc.auto-initialize=true",
                    "idkit.jdbc.validate-schema=true",
                    "idkit.jdbc.table-name=$tableName",
                )
                .run { context ->
                    val lease = context.getBean(io.github.dornol.idkit.worker.WorkerIdLease::class.java)
                    val generator = context.getBean(IdGenerator::class.java)
                    val health = context.getBean(HealthIndicator::class.java)
                    assertEquals(0, lease.workerId)
                    generator.nextId()

                    postgresDataSource.connection.use { connection ->
                        connection.prepareStatement(
                            "UPDATE $tableName SET owner_token = 'foreign-owner' WHERE datacenter_id = 0 AND worker_id = 0",
                        ).use { it.executeUpdate() }
                    }

                    eventually { !lease.isValid }
                    assertThrows<IllegalStateException> { generator.nextId() }
                    assertEquals("DOWN", health.health()!!.status.code)
                    eventually { health.health()!!.status.code == "UP" }

                    val recoveredLease = context.getBean(io.github.dornol.idkit.worker.LeaseRecoveryStatus::class.java).currentLease
                    assertEquals(1, recoveredLease.workerId)
                    generator.nextId()
                    assertTrue(registry.get("idkit.lease.recovery.attempted").counter().count() >= 1.0)
                    assertTrue(registry.get("idkit.lease.recovery.succeeded").counter().count() >= 1.0)
                    assertEquals(
                        listOf("idkit JDBC worker lease lost: workerId=0, datacenterId=0"),
                        errors.list.map { it.formattedMessage },
                        "the loss is logged once, at ERROR, with the identity",
                    )
                    assertNotNull(errors.list.single().throwableProxy, "the cause is logged")
                }
        } finally {
            detach(JdbcIdKitAutoConfiguration::class.java, errors)
        }

        postgresDataSource.connection.use { connection ->
            connection.prepareStatement(
                "UPDATE $tableName SET owner_token = NULL, lease_until = NULL WHERE datacenter_id = 0",
            ).use { it.executeUpdate() }
        }
    }

    private fun eventually(timeoutMillis: Long = 5_000, condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis)
        while (System.nanoTime() < deadline) {
            if (condition()) return
            Thread.sleep(25)
        }
        assertTrue(condition(), "condition was not met before timeout")
    }

    @Test
    fun jdbcStartupRetriesWhenTheOnlyWorkerIsTemporarilyOccupied() {
        val tableName = "idkit_spring_retry_lease"
        val setupScheduler = Executors.newSingleThreadScheduledExecutor()
        val setupStore = JdbcWorkerIdLeaseStore(
            dataSource = postgresDataSource,
            scheduler = setupScheduler,
            tableName = tableName,
        )
        setupStore.initialize(workerCount = 1)
        val occupied = setupStore.tryAcquire(0, 0, "occupied", 5_000)!!
        setupScheduler.schedule({ occupied.close() }, 100, TimeUnit.MILLISECONDS)

        try {
            ApplicationContextRunner()
                .withConfiguration(
                    AutoConfigurations.of(
                        JdbcIdKitAutoConfiguration::class.java,
                    ),
                )
                .withBean(DataSource::class.java, Supplier { postgresDataSource })
                .withPropertyValues(
                    "idkit.backend=jdbc",
                    "idkit.worker-count=1",
                    "idkit.owner=spring-retry-test",
                    "idkit.jdbc.table-name=$tableName",
                    "idkit.jdbc.validate-schema=true",
                    "idkit.acquisition-attempts=4",
                    "idkit.acquisition-retry-delay=150ms",
                )
                .run { context ->
                    assertTrue(context.getBean(io.github.dornol.idkit.worker.WorkerIdLease::class.java).isValid)
                }
        } finally {
            setupStore.close()
            setupScheduler.shutdownNow()
        }
    }

    /** Starts capturing ERROR events of [type]'s logger; pair with [detach]. */
    private fun captureErrors(type: Class<*>): ListAppender<ILoggingEvent> {
        val appender = object : ListAppender<ILoggingEvent>() {
            override fun append(event: ILoggingEvent) {
                if (event.level.isGreaterOrEqual(Level.ERROR)) super.append(event)
            }
        }.apply { start() }
        (LoggerFactory.getLogger(type) as Logger).addAppender(appender)
        return appender
    }

    private fun detach(type: Class<*>, appender: ListAppender<ILoggingEvent>) {
        (LoggerFactory.getLogger(type) as Logger).detachAppender(appender)
    }

    @Test
    fun redisLeaseLossIsLoggedAndFailsClosedWhenRecoveryIsDisabled() {
        val uri = "redis://${redis.host}:${redis.getMappedPort(6379)}"
        val errors = captureErrors(RedisIdKitAutoConfiguration::class.java)
        val client = io.lettuce.core.RedisClient.create(uri)
        try {
            client.connect().use { connection ->
                ApplicationContextRunner()
                    .withConfiguration(
                        AutoConfigurations.of(
                            RedisIdKitAutoConfiguration::class.java,
                            IdKitHealthAutoConfiguration::class.java,
                        ),
                    )
                    .withPropertyValues(
                        "idkit.backend=redis",
                        "idkit.worker-count=2",
                        "idkit.worker-id=1",
                        "idkit.owner=spring-redis-lost",
                        "idkit.redis.uri=$uri",
                        "idkit.redis.key-prefix=test:idkit:lost",
                        "idkit.lease-ttl=1s",
                        "idkit.heartbeat-interval=100ms",
                        "idkit.recovery.enabled=false",
                    )
                    .run { context ->
                        val lease = context.getBean(io.github.dornol.idkit.worker.WorkerIdLease::class.java)
                        val generator = context.getBean(IdGenerator::class.java)
                        generator.nextId()

                        connection.sync().set("test:idkit:lost:0:1", "foreign-owner")

                        eventually { !lease.isValid }
                        assertThrows<IllegalStateException> { generator.nextId() }
                        assertEquals("DOWN", context.getBean(HealthIndicator::class.java).health()!!.status.code)
                        eventually { errors.list.isNotEmpty() }
                        assertEquals(
                            listOf("idkit Redis worker lease lost: workerId=1, datacenterId=0"),
                            errors.list.map { it.formattedMessage },
                        )
                        assertEquals("foreign-owner", connection.sync().get("test:idkit:lost:0:1"), "a lost lease never deletes the new owner's key")
                    }
                connection.sync().del("test:idkit:lost:0:1")
            }
        } finally {
            client.shutdown()
            detach(RedisIdKitAutoConfiguration::class.java, errors)
        }
    }

    @Test
    fun r2dbcLeaseLossIsLoggedAndFailsClosedWhenRecoveryIsDisabled() {
        val tableName = "idkit_spring_r2dbc_lost_lease"
        val errors = captureErrors(R2dbcIdKitAutoConfiguration::class.java)
        val connectionFactory = io.r2dbc.spi.ConnectionFactories.get(
            "r2dbc:postgresql://idkit:idkit@${postgres.host}:${postgres.getMappedPort(5432)}/idkit",
        )
        try {
            ApplicationContextRunner()
                .withConfiguration(
                    AutoConfigurations.of(
                        R2dbcIdKitAutoConfiguration::class.java,
                        IdKitHealthAutoConfiguration::class.java,
                    ),
                )
                .withBean(io.r2dbc.spi.ConnectionFactory::class.java, Supplier { connectionFactory })
                .withPropertyValues(
                    "idkit.backend=r2dbc",
                    "idkit.worker-count=1",
                    "idkit.owner=spring-r2dbc-lost",
                    "idkit.r2dbc.auto-initialize=true",
                    "idkit.r2dbc.table-name=$tableName",
                    "idkit.lease-ttl=1s",
                    "idkit.heartbeat-interval=100ms",
                    "idkit.recovery.enabled=false",
                )
                .run { context ->
                    val lease = context.getBean(io.github.dornol.idkit.worker.WorkerIdLease::class.java)
                    val generator = context.getBean(IdGenerator::class.java)
                    generator.nextId()

                    postgresDataSource.connection.use { connection ->
                        connection.prepareStatement(
                            "UPDATE $tableName SET owner_token = 'foreign-owner' WHERE datacenter_id = 0 AND worker_id = 0",
                        ).use { it.executeUpdate() }
                    }

                    eventually { !lease.isValid }
                    assertThrows<IllegalStateException> { generator.nextId() }
                    assertEquals("DOWN", context.getBean(HealthIndicator::class.java).health()!!.status.code)
                    eventually { errors.list.isNotEmpty() }
                    assertEquals(
                        listOf("idkit R2DBC worker lease lost: workerId=0, datacenterId=0"),
                        errors.list.map { it.formattedMessage },
                    )
                }
            postgresDataSource.connection.use { connection ->
                connection.prepareStatement(
                    "SELECT owner_token FROM $tableName WHERE datacenter_id = 0 AND worker_id = 0",
                ).use { statement ->
                    statement.executeQuery().use { result ->
                        assertTrue(result.next())
                        assertEquals("foreign-owner", result.getString(1), "closing a lost lease never releases the new owner's row")
                    }
                }
            }
        } finally {
            detach(R2dbcIdKitAutoConfiguration::class.java, errors)
        }
    }
}

