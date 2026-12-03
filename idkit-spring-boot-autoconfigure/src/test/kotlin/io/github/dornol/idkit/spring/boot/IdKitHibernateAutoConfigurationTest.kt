package io.github.dornol.idkit.spring.boot

import io.github.dornol.idkit.IdGenerator
import io.github.dornol.idkit.flake.FlakeIdParser
import io.github.dornol.idkit.flake.SnowflakeIdGenerator
import io.github.dornol.idkit.hibernate.IdKitGenerated
import io.github.dornol.idkit.hibernate.IdKitHibernate
import io.github.dornol.idkit.ulid.UlidIdGenerator
import io.github.dornol.idkit.ulid.UlidParser
import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.Id
import org.hibernate.SessionFactory
import org.hibernate.boot.MetadataSources
import org.hibernate.boot.registry.StandardServiceRegistryBuilder
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.boot.autoconfigure.AutoConfigurations
import org.springframework.boot.hibernate.autoconfigure.HibernatePropertiesCustomizer
import org.springframework.boot.test.context.FilteredClassLoader
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import org.springframework.context.ApplicationContext
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.context.annotation.Primary
import java.util.UUID

@Entity
class SpringDefaultEntity {
    @Id
    @IdKitGenerated
    var id: Long? = null
}

@Entity
class SpringOrderEntity {
    @Id
    @IdKitGenerated("orderIds")
    var id: Long? = null
}

@Entity
class SpringUlidEntity {
    @Id
    @IdKitGenerated
    @Column(length = 26)
    var id: String? = null
}

class IdKitHibernateAutoConfigurationTest {

    private val runner = ApplicationContextRunner()
        .withConfiguration(AutoConfigurations.of(IdKitHibernateAutoConfiguration::class.java))

    @Configuration(proxyBeanMethods = false)
    class OneGenerator {
        @Bean
        fun snowflakeIds(): IdGenerator<Long> = SnowflakeIdGenerator(workerId = 1, datacenterId = 0)
    }

    @Configuration(proxyBeanMethods = false)
    class PrimaryAndNamed {
        @Bean
        @Primary
        fun snowflakeIds(): IdGenerator<Long> = SnowflakeIdGenerator(workerId = 1, datacenterId = 0)

        @Bean
        fun orderIds(): IdGenerator<Long> = SnowflakeIdGenerator(workerId = 2, datacenterId = 0)
    }

    @Configuration(proxyBeanMethods = false)
    class TwoWithoutPrimary {
        @Bean
        fun a(): IdGenerator<Long> = SnowflakeIdGenerator(workerId = 1, datacenterId = 0)

        @Bean
        fun b(): IdGenerator<Long> = SnowflakeIdGenerator(workerId = 2, datacenterId = 0)
    }

    private fun ApplicationContext.customizedSettings(initial: Map<String, Any> = emptyMap()): MutableMap<String, Any> {
        val properties = HashMap(initial)
        getBean("idKitHibernatePropertiesCustomizer", HibernatePropertiesCustomizer::class.java).customize(properties)
        return properties
    }

    @Suppress("UNCHECKED_CAST")
    private fun MutableMap<String, Any>.named() = this[IdKitHibernate.GENERATORS] as Map<String, IdGenerator<*>>

    @Test
    fun `a single generator bean becomes the default and is also available by name`() {
        runner.withUserConfiguration(OneGenerator::class.java).run { context ->
            val settings = context.customizedSettings()
            val bean = context.getBean("snowflakeIds")
            assertSame(bean, settings[IdKitHibernate.GENERATOR])
            assertEquals(mapOf("snowflakeIds" to bean), settings.named())
        }
    }

    @Test
    fun `the primary bean is the default when several exist`() {
        runner.withUserConfiguration(PrimaryAndNamed::class.java).run { context ->
            val settings = context.customizedSettings()
            assertSame(context.getBean("snowflakeIds"), settings[IdKitHibernate.GENERATOR])
            assertEquals(setOf("snowflakeIds", "orderIds"), settings.named().keys)
        }
    }

    @Test
    fun `several beans without a primary leave the default unset`() {
        runner.withUserConfiguration(TwoWithoutPrimary::class.java).run { context ->
            val settings = context.customizedSettings()
            assertFalse(settings.containsKey(IdKitHibernate.GENERATOR))
            assertEquals(setOf("a", "b"), settings.named().keys)
        }
    }

    @Test
    fun `no generator beans leave the settings untouched`() {
        runner.run { context ->
            assertTrue(context.customizedSettings().isEmpty())
        }
    }

    @Test
    fun `settings provided elsewhere are kept`() {
        val explicit = SnowflakeIdGenerator(workerId = 9, datacenterId = 0)
        val explicitNamed = mapOf("x" to explicit)
        runner.withUserConfiguration(OneGenerator::class.java).run { context ->
            val settings = context.customizedSettings(
                mapOf(IdKitHibernate.GENERATOR to explicit, IdKitHibernate.GENERATORS to explicitNamed),
            )
            assertSame(explicit, settings[IdKitHibernate.GENERATOR])
            assertSame(explicitNamed, settings[IdKitHibernate.GENERATORS])
        }
    }

    @Test
    fun `can be disabled`() {
        runner.withUserConfiguration(OneGenerator::class.java)
            .withPropertyValues("idkit.hibernate.enabled=false")
            .run { context -> assertFalse(context.containsBean("idKitHibernatePropertiesCustomizer")) }
    }

    @Test
    fun `backs off without idkit-hibernate on the classpath`() {
        runner.withClassLoader(FilteredClassLoader(IdKitHibernate::class.java))
            .run { context -> assertFalse(context.containsBean("idKitHibernatePropertiesCustomizer")) }
    }

    @Test
    fun `picks up the generator created by the local auto-configuration`() {
        ApplicationContextRunner()
            .withConfiguration(
                AutoConfigurations.of(LocalIdKitAutoConfiguration::class.java, IdKitHibernateAutoConfiguration::class.java),
            )
            .withPropertyValues("idkit.generator.type=ULID")
            .run { context ->
                val settings = context.customizedSettings()
                assertTrue(settings[IdKitHibernate.GENERATOR] is UlidIdGenerator)
                assertSessionFactory(settings, SpringUlidEntity::class.java) { sf ->
                    val id = sf.fromTransaction { session -> SpringUlidEntity().also(session::persist).id }
                    assertTrue(UlidParser.isValid(id!!))
                }
            }
    }

    @Test
    fun `entities get ids from the default and the named beans end to end`() {
        runner.withUserConfiguration(PrimaryAndNamed::class.java).run { context ->
            val settings = context.customizedSettings()
            assertSessionFactory(settings, SpringDefaultEntity::class.java, SpringOrderEntity::class.java) { sf ->
                val (defaultId, orderId) = sf.fromTransaction { session ->
                    SpringDefaultEntity().also(session::persist).id!! to SpringOrderEntity().also(session::persist).id!!
                }
                val parser = FlakeIdParser.of(context.getBean("snowflakeIds") as SnowflakeIdGenerator)
                assertEquals(1, parser.workerOf(defaultId))
                assertEquals(2, parser.workerOf(orderId))
            }
        }
    }

    @Test
    fun `without a default an unnamed entity fails at startup`() {
        runner.withUserConfiguration(TwoWithoutPrimary::class.java).run { context ->
            val failure = runCatching {
                assertSessionFactory(context.customizedSettings(), SpringDefaultEntity::class.java) {}
            }.exceptionOrNull()
            val messages = generateSequence(failure) { it.cause }.joinToString(" | ") { it.message.orEmpty() }
            assertTrue(messages.contains("no default generator"), messages)
        }
    }

    private fun assertSessionFactory(settings: Map<String, Any>, vararg entities: Class<*>, block: (SessionFactory) -> Unit) {
        val registry = StandardServiceRegistryBuilder()
            .applySetting("hibernate.connection.url", "jdbc:h2:mem:${UUID.randomUUID()};DB_CLOSE_DELAY=-1")
            .applySetting("hibernate.hbm2ddl.auto", "create-drop")
            .applySettings(settings)
            .build()
        val sf = try {
            MetadataSources(registry).apply { entities.forEach { addAnnotatedClass(it) } }
                .buildMetadata().buildSessionFactory()
        } catch (failure: Throwable) {
            StandardServiceRegistryBuilder.destroy(registry)
            throw failure
        }
        try {
            block(sf)
        } finally {
            sf.close()
        }
    }

    @Test
    fun `IdKitProperties has no Hibernate-specific state`() {
        // idkit.hibernate.enabled is read by the condition only; binding must not require a field.
        assertNull(IdKitProperties::class.java.declaredFields.firstOrNull { it.name == "hibernate" })
    }
}
