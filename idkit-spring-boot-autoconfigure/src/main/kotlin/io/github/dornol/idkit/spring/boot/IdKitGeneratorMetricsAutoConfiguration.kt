package io.github.dornol.idkit.spring.boot

import io.github.dornol.idkit.IdGenerator
import io.github.dornol.idkit.IdGeneratorListener
import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.core.instrument.Tags
import org.springframework.boot.autoconfigure.AutoConfiguration
import org.springframework.boot.autoconfigure.condition.AnyNestedCondition
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.ConfigurationCondition
import org.springframework.context.annotation.Conditional

/**
 * Publishes the generator's edge events (clock regressions, sequence overflows, UUID v7 counter
 * borrows) to Micrometer, tagged with `type` = the configured `idkit.generator.type`.
 *
 * Active only when idkit itself creates a generator that reports such events: a lease backend is
 * configured (Snowflake/Flake), or `idkit.generator.type` is `UUID_V7` or `ULID`. An application
 * `IdGeneratorListener` bean replaces the Micrometer listener.
 */
@AutoConfiguration(
    before = [
        LocalIdKitAutoConfiguration::class,
        JdbcIdKitAutoConfiguration::class,
        RedisIdKitAutoConfiguration::class,
        R2dbcIdKitAutoConfiguration::class,
    ],
    // Evaluated after Spring Boot has created its MeterRegistry; otherwise @ConditionalOnBean fails.
    afterName = [
        "org.springframework.boot.micrometer.metrics.autoconfigure.MetricsAutoConfiguration",
        "org.springframework.boot.micrometer.metrics.autoconfigure.CompositeMeterRegistryAutoConfiguration",
        "org.springframework.boot.micrometer.metrics.autoconfigure.export.simple.SimpleMetricsExportAutoConfiguration",
    ],
)
@ConditionalOnClass(MeterRegistry::class, IdGenerator::class)
@ConditionalOnBean(MeterRegistry::class)
@ConditionalOnProperty(prefix = "idkit.metrics", name = ["enabled"], havingValue = "true", matchIfMissing = true)
@Conditional(IdKitGeneratorMetricsAutoConfiguration.OnEventReportingGenerator::class)
@EnableConfigurationProperties(IdKitProperties::class)
class IdKitGeneratorMetricsAutoConfiguration {
    @Bean
    @ConditionalOnMissingBean(IdGeneratorListener::class)
    fun idKitGeneratorListener(registry: MeterRegistry, properties: IdKitProperties): IdGeneratorListener =
        MicrometerIdGeneratorListener(
            registry,
            properties.metrics.generatorPrefix,
            Tags.of("type", properties.generator.type.name.lowercase()),
        )

    internal class OnEventReportingGenerator :
        AnyNestedCondition(ConfigurationCondition.ConfigurationPhase.REGISTER_BEAN) {
        @ConditionalOnProperty(prefix = "idkit", name = ["backend"])
        class LeaseBackend

        @ConditionalOnProperty(prefix = "idkit.generator", name = ["type"], havingValue = "UUID_V7")
        class UuidV7

        @ConditionalOnProperty(prefix = "idkit.generator", name = ["type"], havingValue = "ULID")
        class Ulid
    }
}
