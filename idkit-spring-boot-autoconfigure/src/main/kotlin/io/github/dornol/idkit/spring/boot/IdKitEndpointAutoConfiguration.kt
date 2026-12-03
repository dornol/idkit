package io.github.dornol.idkit.spring.boot

import io.github.dornol.idkit.IdGenerator
import io.github.dornol.idkit.worker.LeaseRecoveryStatus
import io.github.dornol.idkit.worker.WorkerIdLease
import org.springframework.boot.actuate.endpoint.annotation.Endpoint
import org.springframework.boot.actuate.endpoint.annotation.ReadOperation
import org.springframework.boot.autoconfigure.AutoConfiguration
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.context.annotation.Bean
import org.springframework.beans.factory.ObjectProvider

@AutoConfiguration(
    afterName = [
        "io.github.dornol.idkit.spring.boot.JdbcIdKitAutoConfiguration",
        "io.github.dornol.idkit.spring.boot.RedisIdKitAutoConfiguration",
        "io.github.dornol.idkit.spring.boot.R2dbcIdKitAutoConfiguration",
        "io.github.dornol.idkit.spring.boot.LocalIdKitAutoConfiguration",
    ],
)
@ConditionalOnClass(Endpoint::class)
@ConditionalOnBean(IdGenerator::class)
@ConditionalOnProperty(prefix = "idkit.endpoint", name = ["enabled"], havingValue = "true", matchIfMissing = true)
class IdKitEndpointAutoConfiguration {
    /**
     * Providers are resolved lazily on every read: the application may register several
     * [IdGenerator] beans (injecting a single one would fail startup), and the active lease
     * changes whenever automatic recovery swaps in a new worker identity.
     */
    @Bean
    fun idKitEndpoint(
        generators: ObjectProvider<IdGenerator<*>>,
        lease: ObjectProvider<WorkerIdLease>,
        recovery: ObjectProvider<LeaseRecoveryStatus>,
    ): IdKitEndpoint = IdKitEndpoint(
        generators = { generators.orderedStream().toList() },
        lease = { lease.ifAvailable },
        recovery = { recovery.ifAvailable },
    )
}

@Endpoint(id = "idkit")
class IdKitEndpoint internal constructor(
    private val generators: () -> List<IdGenerator<*>>,
    private val lease: () -> WorkerIdLease?,
    private val recovery: () -> LeaseRecoveryStatus?,
) {
    constructor(
        generator: IdGenerator<*>,
        lease: WorkerIdLease?,
        recovery: LeaseRecoveryStatus?,
    ) : this({ listOf(generator) }, { lease }, { recovery })

    @ReadOperation
    fun info(): Map<String, Any?> = buildMap {
        val generatorNames = generators().map { it.javaClass.name }
        put("generator", generatorNames.singleOrNull())
        put("generators", generatorNames)
        val recoveryStatus = recovery()
        // After recovery the initially injected lease is closed; report the one in use.
        val currentLease = recoveryStatus?.currentLease ?: lease()
        currentLease?.let {
            put("workerId", it.workerId)
            put("datacenterId", it.datacenterId)
            put("fencingToken", it.fencingToken)
            put("leaseValid", it.isValid)
            put("remainingTtlMillis", it.remainingTtlMillis)
        }
        recoveryStatus?.let {
            put("recovering", it.isRecovering)
            put("recoveryAttempts", it.recoveryAttempts)
            put("recoveryFailures", it.recoveryFailures)
            put("lastRecoveryFailure", it.lastRecoveryFailure?.message)
        }
    }
}
