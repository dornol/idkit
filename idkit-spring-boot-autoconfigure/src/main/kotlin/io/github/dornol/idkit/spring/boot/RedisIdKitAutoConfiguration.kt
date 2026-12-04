package io.github.dornol.idkit.spring.boot

import io.github.dornol.idkit.IdGenerator
import io.github.dornol.idkit.IdGeneratorListener
import io.github.dornol.idkit.redis.NoopRedisLeaseMetrics
import io.github.dornol.idkit.redis.RedisLeaseFailureListener
import io.github.dornol.idkit.redis.RedisLeaseMetrics
import io.github.dornol.idkit.redis.RedisWorkerIdLeaseStore
import io.github.dornol.idkit.worker.LeaseRecoveryMetrics
import io.github.dornol.idkit.worker.LeasedIdGenerator
import io.github.dornol.idkit.worker.NoopLeaseRecoveryMetrics
import io.github.dornol.idkit.worker.RecoveringLeasedIdGenerator
import io.github.dornol.idkit.worker.WorkerIdLease
import io.lettuce.core.RedisClient
import io.lettuce.core.RedisURI
import io.lettuce.core.api.StatefulRedisConnection
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.ObjectProvider
import org.springframework.beans.factory.annotation.Qualifier
import org.springframework.boot.autoconfigure.AutoConfiguration
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.context.annotation.Bean

@AutoConfiguration
@ConditionalOnClass(RedisWorkerIdLeaseStore::class)
@ConditionalOnProperty(prefix = "idkit", name = ["backend"], havingValue = "redis")
@EnableConfigurationProperties(IdKitProperties::class)
class RedisIdKitAutoConfiguration {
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

    @Bean(destroyMethod = "shutdown")
    @ConditionalOnMissingBean(name = ["idKitRedisClient"])
    fun idKitRedisClient(properties: IdKitProperties): RedisClient {
        val uri = RedisURI.create(properties.redis.uri)
        uri.timeout = properties.backendOperationTimeout
        return RedisClient.create(uri)
    }

    @Bean(destroyMethod = "close")
    @ConditionalOnMissingBean(name = ["idKitRedisConnection"])
    fun idKitRedisConnection(
        @Qualifier("idKitRedisClient") client: RedisClient,
    ): StatefulRedisConnection<String, String> =
        client.connect()

    @Bean(destroyMethod = "close")
    @ConditionalOnMissingBean(RedisWorkerIdLeaseStore::class)
    fun redisWorkerIdLeaseStore(
        @Qualifier("idKitRedisConnection")
        connection: StatefulRedisConnection<String, String>,
        @Qualifier("idKitScheduler")
        idKitScheduler: ScheduledExecutorService,
        properties: IdKitProperties,
        metrics: RedisLeaseMetrics,
    ): RedisWorkerIdLeaseStore {
        // Validate first, so a bad setting is reported by its property name rather than by the
        // store's constructor argument.
        IdKitAutoConfigurationSupport.validateStoreSettings(properties)
        return createStore(connection, idKitScheduler, properties, metrics)
    }

    private fun createStore(
        connection: StatefulRedisConnection<String, String>,
        idKitScheduler: ScheduledExecutorService,
        properties: IdKitProperties,
        metrics: RedisLeaseMetrics,
    ) = RedisWorkerIdLeaseStore(
        commands = connection.sync(),
        scheduler = idKitScheduler,
        keyPrefix = properties.redis.keyPrefixForNamespace(properties.leaseNamespace),
        heartbeatIntervalMillis = properties.heartbeatInterval?.toMillis(),
        failureListener = RedisLeaseFailureListener { workerId, datacenterId, cause ->
            log.error("idkit Redis worker lease lost: workerId={}, datacenterId={}", workerId, datacenterId, cause)
        },
        metrics = metrics,
    )

    @Bean
    @ConditionalOnMissingBean(RedisLeaseMetrics::class)
    fun redisLeaseMetrics(): RedisLeaseMetrics = NoopRedisLeaseMetrics

    @Bean
    @ConditionalOnMissingBean(LeaseRecoveryMetrics::class)
    fun leaseRecoveryMetrics(): LeaseRecoveryMetrics = NoopLeaseRecoveryMetrics

    @Bean(destroyMethod = "close")
    fun idKitWorkerIdLease(
        store: RedisWorkerIdLeaseStore,
        properties: IdKitProperties,
    ): WorkerIdLease {
        IdKitAutoConfigurationSupport.validateCommon(properties)
        IdKitGeneratorFactory.validate(properties)
        IdKitAutoConfigurationSupport.sleepStartupJitter(properties.startupJitter.toMillis())
        return acquire(store, properties)
    }

    @Bean(destroyMethod = "close")
    @ConditionalOnMissingBean(IdGenerator::class)
    fun idGenerator(
        lease: WorkerIdLease,
        properties: IdKitProperties,
        store: RedisWorkerIdLeaseStore,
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

    private fun acquire(store: RedisWorkerIdLeaseStore, properties: IdKitProperties): WorkerIdLease {
        if (properties.workerId == null) {
            return store.acquireAny(
                workerCount = properties.workerCount,
                datacenterId = properties.datacenterId,
                owner = properties.owner,
                ttlMillis = properties.leaseTtl.toMillis(),
                acquisitionAttempts = properties.acquisitionAttempts,
                acquisitionRetryDelayMillis = properties.acquisitionRetryDelay.toMillis(),
            )
        }
        val fixedWorkerId = requireNotNull(properties.workerId)
        return IdKitAutoConfigurationSupport.acquireConfigured(
            properties = properties,
            backend = "Redis",
            tryAcquire = { workerId ->
                check(workerId == fixedWorkerId)
                store.tryAcquire(
                    workerId = fixedWorkerId,
                    datacenterId = properties.datacenterId,
                    owner = properties.owner,
                    ttlMillis = properties.leaseTtl.toMillis(),
                )
            },
        )
    }

    private fun IdKitProperties.Redis.keyPrefixForNamespace(namespace: String?): String =
        namespace?.let { "${keyPrefix}:$it" } ?: keyPrefix
}
