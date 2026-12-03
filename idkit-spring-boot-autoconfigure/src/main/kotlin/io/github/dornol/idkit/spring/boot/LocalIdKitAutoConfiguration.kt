package io.github.dornol.idkit.spring.boot

import io.github.dornol.idkit.IdGenerator
import io.github.dornol.idkit.IdGeneratorListener
import io.github.dornol.idkit.nanoid.NanoIdGenerator
import io.github.dornol.idkit.ulid.UlidIdGenerator
import io.github.dornol.idkit.uuidv7.UuidV7IdGenerator
import java.util.UUID
import org.springframework.beans.factory.ObjectProvider
import org.springframework.boot.autoconfigure.AutoConfiguration
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.context.annotation.Bean

/** Auto-configures generators that do not require a distributed worker lease. */
@AutoConfiguration
@ConditionalOnClass(IdGenerator::class)
@EnableConfigurationProperties(IdKitProperties::class)
class LocalIdKitAutoConfiguration {
    @Bean
    @ConditionalOnProperty(prefix = "idkit.generator", name = ["type"], havingValue = "UUID_V7")
    @ConditionalOnMissingBean(IdGenerator::class)
    fun uuidV7IdGenerator(
        properties: IdKitProperties,
        listener: ObjectProvider<IdGeneratorListener>,
    ): IdGenerator<UUID> = UuidV7IdGenerator(
        listener = listener.idKitListener(),
        counterMode = properties.generator.uuidV7CounterMode,
    )

    @Bean
    @ConditionalOnProperty(prefix = "idkit.generator", name = ["type"], havingValue = "ULID")
    @ConditionalOnMissingBean(IdGenerator::class)
    fun ulidIdGenerator(listener: ObjectProvider<IdGeneratorListener>): IdGenerator<String> =
        UlidIdGenerator(listener = listener.idKitListener())

    @Bean
    @ConditionalOnProperty(prefix = "idkit.generator", name = ["type"], havingValue = "NANOID")
    @ConditionalOnMissingBean(IdGenerator::class)
    fun nanoIdGenerator(properties: IdKitProperties): IdGenerator<String> =
        NanoIdGenerator(properties.generator.nanoSize, properties.generator.nanoAlphabet)
}
