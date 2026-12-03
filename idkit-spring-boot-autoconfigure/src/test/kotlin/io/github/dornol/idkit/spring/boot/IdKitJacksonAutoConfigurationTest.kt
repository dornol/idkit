package io.github.dornol.idkit.spring.boot

import tools.jackson.databind.json.JsonMapper
import io.github.dornol.idkit.jackson.IdKitJacksonModule
import io.github.dornol.idkit.jackson.JsonStringId
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.boot.autoconfigure.AutoConfigurations
import org.springframework.boot.jackson.autoconfigure.JacksonAutoConfiguration
import org.springframework.boot.test.context.FilteredClassLoader
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration

class IdKitJacksonAutoConfigurationTest {

    private val plain = JsonMapper()

    /** Tree comparison: property order is ignored, but `"1"` and `1` stay different. */
    private fun assertJson(expected: String, actual: String) =
        assertEquals(plain.readTree(expected), plain.readTree(actual), "expected $expected but was $actual")

    class OrderDto {
        @field:JsonStringId
        var id: Long = 1846082910928265217
        var quantity: Long = 2
    }

    private val runner = ApplicationContextRunner()
        .withConfiguration(AutoConfigurations.of(IdKitJacksonAutoConfiguration::class.java))

    private val withJackson = ApplicationContextRunner()
        .withConfiguration(
            AutoConfigurations.of(JacksonAutoConfiguration::class.java, IdKitJacksonAutoConfiguration::class.java),
        )

    @Test
    fun `registers the annotation-only module by default`() {
        runner.run { context ->
            val module = context.getBean(IdKitJacksonModule::class.java)
            assertFalse(module.allLongsAsStrings)
        }
    }

    @Test
    fun `all-longs-as-strings switches the module mode`() {
        runner.withPropertyValues("idkit.jackson.all-longs-as-strings=true").run { context ->
            assertTrue(context.getBean(IdKitJacksonModule::class.java).allLongsAsStrings)
        }
    }

    @Test
    fun `can be disabled`() {
        runner.withPropertyValues("idkit.jackson.enabled=false").run { context ->
            assertTrue(context.getBeansOfType(IdKitJacksonModule::class.java).isEmpty())
        }
    }

    @Test
    fun `backs off without idkit-jackson on the classpath`() {
        runner.withClassLoader(FilteredClassLoader(IdKitJacksonModule::class.java)).run { context ->
            assertFalse(context.containsBean("idKitJacksonModule"))
        }
    }

    @Configuration(proxyBeanMethods = false)
    class CustomModule {
        @Bean
        fun customIdKitModule() = IdKitJacksonModule(allLongsAsStrings = true)
    }

    @Test
    fun `an application-defined module replaces the auto-configured one`() {
        runner.withUserConfiguration(CustomModule::class.java).run { context ->
            val modules = context.getBeansOfType(IdKitJacksonModule::class.java)
            assertEquals(setOf("customIdKitModule"), modules.keys)
            assertSame(context.getBean("customIdKitModule"), modules.values.single())
        }
    }

    @Test
    fun `the application ObjectMapper writes annotated ids as strings`() {
        withJackson.run { context ->
            val mapper = context.getBean(JsonMapper::class.java)
            assertJson("""{"id":"1846082910928265217","quantity":2}""", mapper.writeValueAsString(OrderDto()))
            assertEquals(42L, mapper.readValue("""{"id":"42","quantity":1}""", OrderDto::class.java).id)
        }
    }

    @Test
    fun `the application ObjectMapper writes every long as a string in all-longs mode`() {
        withJackson.withPropertyValues("idkit.jackson.all-longs-as-strings=true").run { context ->
            val mapper = context.getBean(JsonMapper::class.java)
            assertJson("""{"id":"1846082910928265217","quantity":"2"}""", mapper.writeValueAsString(OrderDto()))
        }
    }

    @Test
    fun `disabling the integration leaves the ObjectMapper untouched`() {
        withJackson.withPropertyValues("idkit.jackson.enabled=false").run { context ->
            val mapper = context.getBean(JsonMapper::class.java)
            assertJson("""{"id":1846082910928265217,"quantity":2}""", mapper.writeValueAsString(OrderDto()))
        }
    }
}
