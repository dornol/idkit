package io.github.dornol.idkit.spring.boot

import io.github.dornol.idkit.redis.MicrometerRedisLeaseMetrics
import io.github.dornol.idkit.redis.NoopRedisLeaseMetrics
import io.github.dornol.idkit.redis.RedisLeaseMetrics
import io.github.dornol.idkit.worker.LeaseRecoveryMetrics
import io.github.dornol.idkit.worker.NoopLeaseRecoveryMetrics
import io.micrometer.core.instrument.MeterRegistry
import org.springframework.boot.autoconfigure.AutoConfiguration
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.context.annotation.Bean

@AutoConfiguration(
    before = [RedisIdKitAutoConfiguration::class],
    // Evaluated after Spring Boot has created its MeterRegistry; otherwise @ConditionalOnBean fails.
    afterName = [
        "org.springframework.boot.micrometer.metrics.autoconfigure.MetricsAutoConfiguration",
        "org.springframework.boot.micrometer.metrics.autoconfigure.CompositeMeterRegistryAutoConfiguration",
        "org.springframework.boot.micrometer.metrics.autoconfigure.export.simple.SimpleMetricsExportAutoConfiguration",
    ],
)
@ConditionalOnClass(MeterRegistry::class)
@ConditionalOnBean(MeterRegistry::class)
@ConditionalOnProperty(prefix = "idkit", name = ["backend"], havingValue = "redis")
class RedisMicrometerIdKitAutoConfiguration {
    @Bean
    @ConditionalOnMissingBean(RedisLeaseMetrics::class)
    fun redisLeaseMetrics(
        registry: MeterRegistry,
        properties: IdKitProperties,
    ): RedisLeaseMetrics = if (properties.metrics.enabled) {
        MicrometerRedisLeaseMetrics(registry, "${properties.metrics.prefix}.redis.lease")
    } else {
        NoopRedisLeaseMetrics
    }

    @Bean
    @ConditionalOnMissingBean(LeaseRecoveryMetrics::class)
    fun leaseRecoveryMetrics(
        registry: MeterRegistry,
        properties: IdKitProperties,
    ): LeaseRecoveryMetrics = if (properties.metrics.enabled) {
        MicrometerLeaseRecoveryMetrics(registry, "${properties.metrics.prefix}.recovery")
    } else {
        NoopLeaseRecoveryMetrics
    }
}
