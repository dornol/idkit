package io.github.dornol.idkit.spring.boot

import org.springframework.boot.autoconfigure.AutoConfiguration
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication
import org.springframework.context.annotation.Bean
import org.springframework.format.FormatterRegistry
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer

/**
 * Registers [IdKitFormatters] with Spring MVC, so controllers bind `@EncodedId` `Long` parameters
 * from their encoded text and TypeID strings to `TypeIdComponents`.
 *
 * `idkit.web.enabled=false` turns the registration off.
 *
 * @since 4.0.0
 */
@AutoConfiguration
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@ConditionalOnClass(WebMvcConfigurer::class)
@ConditionalOnProperty(prefix = "idkit.web", name = ["enabled"], havingValue = "true", matchIfMissing = true)
class IdKitWebMvcAutoConfiguration {
    @Bean
    fun idKitWebMvcConfigurer(): WebMvcConfigurer = object : WebMvcConfigurer {
        override fun addFormatters(registry: FormatterRegistry) = IdKitFormatters.register(registry)
    }
}
