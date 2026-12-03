package io.github.dornol.idkit.spring.boot

import io.github.dornol.idkit.r2dbc.MicrometerR2dbcLeaseMetrics
import io.github.dornol.idkit.r2dbc.NoopR2dbcLeaseMetrics
import io.github.dornol.idkit.r2dbc.R2dbcLeaseMetrics
import io.github.dornol.idkit.worker.LeaseRecoveryMetrics
import io.github.dornol.idkit.worker.NoopLeaseRecoveryMetrics
import io.micrometer.core.instrument.MeterRegistry
import org.springframework.boot.autoconfigure.AutoConfiguration
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.context.annotation.Bean

/**
 * Micrometer metrics for the R2DBC lease backend (`<idkit.metrics.prefix>.r2dbc.lease.*` and
 * `<idkit.metrics.prefix>.recovery.*`).
 *
 * @since 4.0.0
 */
@AutoConfiguration(
    before = [R2dbcIdKitAutoConfiguration::class],
    // Evaluated after Spring Boot has created its MeterRegistry; otherwise @ConditionalOnBean fails.
    afterName = [
        "org.springframework.boot.micrometer.metrics.autoconfigure.MetricsAutoConfiguration",
        "org.springframework.boot.micrometer.metrics.autoconfigure.CompositeMeterRegistryAutoConfiguration",
        "org.springframework.boot.micrometer.metrics.autoconfigure.export.simple.SimpleMetricsExportAutoConfiguration",
    ],
)
@ConditionalOnClass(MeterRegistry::class, R2dbcLeaseMetrics::class)
@ConditionalOnBean(MeterRegistry::class)
@ConditionalOnProperty(prefix = "idkit", name = ["backend"], havingValue = "r2dbc")
class R2dbcMicrometerIdKitAutoConfiguration {
    @Bean
    @ConditionalOnMissingBean(R2dbcLeaseMetrics::class)
    fun r2dbcLeaseMetrics(
        registry: MeterRegistry,
        properties: IdKitProperties,
    ): R2dbcLeaseMetrics = if (properties.metrics.enabled) {
        MicrometerR2dbcLeaseMetrics(registry, "${properties.metrics.prefix}.r2dbc.lease")
    } else {
        NoopR2dbcLeaseMetrics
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
