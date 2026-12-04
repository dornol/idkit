package io.github.dornol.idkit.spring.boot

import io.github.dornol.idkit.IdGenerator
import io.github.dornol.idkit.IdGeneratorListener
import io.github.dornol.idkit.r2dbc.NoopR2dbcLeaseMetrics
import io.github.dornol.idkit.r2dbc.R2dbcLeaseDialect
import io.github.dornol.idkit.r2dbc.R2dbcLeaseFailureListener
import io.github.dornol.idkit.r2dbc.R2dbcLeaseMetrics
import io.github.dornol.idkit.r2dbc.R2dbcWorkerIdLeaseStore
import io.github.dornol.idkit.worker.LeaseRecoveryMetrics
import io.github.dornol.idkit.worker.LeasedIdGenerator
import io.github.dornol.idkit.worker.NoopLeaseRecoveryMetrics
import io.github.dornol.idkit.worker.RecoveringLeasedIdGenerator
import io.github.dornol.idkit.worker.SystemLeaseClock
import io.github.dornol.idkit.worker.WorkerIdLease
import io.r2dbc.spi.ConnectionFactory
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.ObjectProvider
import org.springframework.beans.factory.annotation.Qualifier
import org.springframework.boot.autoconfigure.AutoConfiguration
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.context.ApplicationContext
import org.springframework.context.annotation.Bean

/**
 * Leases worker identities through R2DBC (`idkit.backend=r2dbc`), for applications whose only
 * database access is R2DBC. Uses the application's `ConnectionFactory` (or the one named by
 * `idkit.r2dbc.connection-factory-bean-name`) and the same startup, recovery, and health behavior
 * as the JDBC backend.
 *
 * @since 4.0.0
 */
@AutoConfiguration(afterName = ["org.springframework.boot.r2dbc.autoconfigure.R2dbcAutoConfiguration"])
@ConditionalOnClass(R2dbcWorkerIdLeaseStore::class, ConnectionFactory::class)
@ConditionalOnProperty(prefix = "idkit", name = ["backend"], havingValue = "r2dbc")
@EnableConfigurationProperties(IdKitProperties::class)
class R2dbcIdKitAutoConfiguration {
    private val log = LoggerFactory.getLogger(javaClass)

    @Bean(name = ["idKitScheduler"], destroyMethod = "shutdown")
    @ConditionalOnMissingBean(name = ["idKitScheduler"])
    fun idKitScheduler(): ScheduledExecutorService =
        Executors.newSingleThreadScheduledExecutor { runnable ->
            Thread(runnable, "idkit-lease-heartbeat").apply { isDaemon = true }
        }

    @Bean(name = ["idKitRecoveryScheduler"], destroyMethod = "shutdown")
    @ConditionalOnMissingBean(name = ["idKitRecoveryScheduler"])
    fun idKitRecoveryScheduler(): ScheduledExecutorService =
        Executors.newSingleThreadScheduledExecutor { runnable ->
            Thread(runnable, "idkit-lease-recovery").apply { isDaemon = true }
        }

    @Bean(destroyMethod = "close")
    @ConditionalOnBean(ConnectionFactory::class)
    @ConditionalOnMissingBean(R2dbcWorkerIdLeaseStore::class)
    fun r2dbcWorkerIdLeaseStore(
        applicationContext: ApplicationContext,
        @Qualifier("idKitScheduler")
        idKitScheduler: ScheduledExecutorService,
        properties: IdKitProperties,
        metrics: R2dbcLeaseMetrics,
    ): R2dbcWorkerIdLeaseStore {
        // Validate first, so a bad setting is reported by its property name rather than by the
        // store's constructor argument.
        IdKitAutoConfigurationSupport.validateStoreSettings(properties)
        IdKitAutoConfigurationSupport.validateR2dbc(properties)
        val connectionFactory = applicationContext.idKitConnectionFactory(properties)
        warnIfUnpooled(connectionFactory)
        return createStore(connectionFactory, idKitScheduler, properties, metrics)
    }

    private fun createStore(
        connectionFactory: ConnectionFactory,
        idKitScheduler: ScheduledExecutorService,
        properties: IdKitProperties,
        metrics: R2dbcLeaseMetrics,
    ) = R2dbcWorkerIdLeaseStore(
        connectionFactory = connectionFactory,
        scheduler = idKitScheduler,
        dialect = properties.r2dbc.dialect.toDialect(),
        tableName = properties.r2dbc.tableName.forNamespace(properties.leaseNamespace),
        failureListener = R2dbcLeaseFailureListener { workerId, datacenterId, cause ->
            log.error("idkit R2DBC worker lease lost: workerId={}, datacenterId={}", workerId, datacenterId, cause)
        },
        metrics = metrics,
        clock = SystemLeaseClock,
        clockSkewAllowanceMillis = properties.r2dbc.clockSkewAllowance.toMillis(),
        operationTimeout = properties.backendOperationTimeout,
        heartbeatIntervalMillis = properties.heartbeatInterval?.toMillis(),
    )

    @Bean
    @ConditionalOnMissingBean(R2dbcLeaseMetrics::class)
    fun r2dbcLeaseMetrics(): R2dbcLeaseMetrics = NoopR2dbcLeaseMetrics

    @Bean
    @ConditionalOnMissingBean(LeaseRecoveryMetrics::class)
    fun leaseRecoveryMetrics(): LeaseRecoveryMetrics = NoopLeaseRecoveryMetrics

    @Bean(destroyMethod = "close")
    @ConditionalOnBean(R2dbcWorkerIdLeaseStore::class)
    fun idKitWorkerIdLease(
        store: R2dbcWorkerIdLeaseStore,
        properties: IdKitProperties,
    ): WorkerIdLease {
        IdKitAutoConfigurationSupport.validateCommon(properties)
        IdKitAutoConfigurationSupport.validateR2dbc(properties)
        IdKitGeneratorFactory.validate(properties)
        IdKitAutoConfigurationSupport.sleepStartupJitter(properties.startupJitter.toMillis())
        if (properties.r2dbc.autoInitialize) {
            store.initialize(properties.workerCount, properties.datacenterId)
        }
        if (properties.r2dbc.validateSchema) {
            store.validateSchema(properties.workerCount, properties.datacenterId)
        }
        return acquire(store, properties)
    }

    @Bean(destroyMethod = "close")
    @ConditionalOnBean(R2dbcWorkerIdLeaseStore::class)
    @ConditionalOnMissingBean(IdGenerator::class)
    fun idGenerator(
        lease: WorkerIdLease,
        properties: IdKitProperties,
        store: R2dbcWorkerIdLeaseStore,
        @Qualifier("idKitScheduler")
        idKitScheduler: ScheduledExecutorService,
        @Qualifier("idKitRecoveryScheduler")
        idKitRecoveryScheduler: ScheduledExecutorService,
        recoveryMetrics: LeaseRecoveryMetrics,
        listener: ObjectProvider<IdGeneratorListener>,
    ): IdGenerator<Long> {
        val generatorListener = listener.idKitListener()
        val factory = { acquired: WorkerIdLease ->
            IdKitGeneratorFactory.create(acquired, properties, generatorListener)
        }
        if (!properties.recovery.enabled) return LeasedIdGenerator(factory(lease), lease)
        return RecoveringLeasedIdGenerator(
            initialLease = lease,
            initialGenerator = factory(lease),
            scheduler = idKitScheduler,
            recoveryScheduler = idKitRecoveryScheduler,
            recoveryRetryDelayMillis = properties.recovery.retryDelay.toMillis(),
            recoveryRetryJitterMillis = properties.recovery.retryJitter.toMillis(),
            recoveryMaxRetryDelayMillis = properties.recovery.maxRetryDelay.toMillis(),
            acquire = { acquire(store, properties) },
            generatorFactory = factory,
            metrics = recoveryMetrics,
        )
    }

    private fun acquire(store: R2dbcWorkerIdLeaseStore, properties: IdKitProperties): WorkerIdLease =
        IdKitAutoConfigurationSupport.acquireConfigured(
            properties = properties,
            backend = "R2DBC",
            tryAcquire = { workerId ->
                store.tryAcquire(
                    workerId = workerId,
                    datacenterId = properties.datacenterId,
                    owner = properties.owner,
                    ttlMillis = properties.leaseTtl.toMillis(),
                )
            },
            onFailure = { attempt, retrying, failure ->
                log.warn("idkit R2DBC lease acquisition attempt {} failed; retrying={}", attempt, retrying, failure)
            },
        )

    /**
     * Without a pool every heartbeat opens and authenticates a new connection, which some
     * databases (SQL Server, Oracle) throttle under load. Boot pools automatically once
     * `io.r2dbc:r2dbc-pool` is on the classpath; a wrong guess here only costs a log line.
     */
    private fun warnIfUnpooled(connectionFactory: ConnectionFactory) {
        if (R2dbcPoolDetection.isPooled(connectionFactory)) return
        log.warn(
            "idkit R2DBC lease store uses a ConnectionFactory without a connection pool ({}); every " +
                "heartbeat opens a new connection. Add io.r2dbc:r2dbc-pool so Spring Boot pools it, " +
                "or wrap the factory in an io.r2dbc.pool.ConnectionPool.",
            connectionFactory.javaClass.name,
        )
    }

    private fun String.forNamespace(namespace: String?): String = namespace?.let { "${this}_$it" } ?: this

    private fun ApplicationContext.idKitConnectionFactory(properties: IdKitProperties): ConnectionFactory =
        properties.r2dbc.connectionFactoryBeanName?.let { getBean(it, ConnectionFactory::class.java) }
            ?: getBean(ConnectionFactory::class.java)

    private fun IdKitProperties.R2dbcDialect.toDialect(): R2dbcLeaseDialect = when (this) {
        IdKitProperties.R2dbcDialect.POSTGRESQL -> R2dbcLeaseDialect.POSTGRESQL
        IdKitProperties.R2dbcDialect.MYSQL -> R2dbcLeaseDialect.MYSQL
        IdKitProperties.R2dbcDialect.MARIADB -> R2dbcLeaseDialect.MARIADB
        IdKitProperties.R2dbcDialect.MSSQL -> R2dbcLeaseDialect.MSSQL
        IdKitProperties.R2dbcDialect.ORACLE -> R2dbcLeaseDialect.ORACLE
    }
}
