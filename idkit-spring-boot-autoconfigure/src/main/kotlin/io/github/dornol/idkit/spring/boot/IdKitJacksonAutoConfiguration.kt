package io.github.dornol.idkit.spring.boot

import tools.jackson.databind.json.JsonMapper
import io.github.dornol.idkit.jackson.IdKitJacksonModule
import org.springframework.boot.autoconfigure.AutoConfiguration
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.context.annotation.Bean

/**
 * Registers [IdKitJacksonModule] as a bean when `idkit-jackson` is on the classpath. Spring Boot's
 * Jackson auto-configuration adds every `JacksonModule` bean to the application `JsonMapper`, so
 * `@JsonStringId` works without further setup.
 *
 * `idkit.jackson.all-longs-as-strings=true` switches the module to writing every `Long` as a
 * string; `idkit.jackson.enabled=false` turns the registration off.
 *
 * @since 4.0.0
 */
@AutoConfiguration
@ConditionalOnClass(JsonMapper::class, IdKitJacksonModule::class)
@ConditionalOnProperty(prefix = "idkit.jackson", name = ["enabled"], havingValue = "true", matchIfMissing = true)
@EnableConfigurationProperties(IdKitProperties::class)
class IdKitJacksonAutoConfiguration {
    @Bean
    @ConditionalOnMissingBean
    fun idKitJacksonModule(properties: IdKitProperties): IdKitJacksonModule =
        IdKitJacksonModule(allLongsAsStrings = properties.jackson.allLongsAsStrings)
}
