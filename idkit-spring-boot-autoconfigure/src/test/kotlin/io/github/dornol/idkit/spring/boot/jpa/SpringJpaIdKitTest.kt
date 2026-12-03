package io.github.dornol.idkit.spring.boot.jpa

import io.github.dornol.idkit.IdGenerator
import io.github.dornol.idkit.flake.FlakeIdParser
import io.github.dornol.idkit.flake.SnowflakeIdGenerator
import io.github.dornol.idkit.hibernate.IdKitGenerated
import io.github.dornol.idkit.jackson.JsonStringId
import io.github.dornol.idkit.spring.boot.IdKitHibernateAutoConfiguration
import io.github.dornol.idkit.spring.boot.IdKitJacksonAutoConfiguration
import io.github.dornol.idkit.spring.boot.LocalIdKitAutoConfiguration
import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.EntityManagerFactory
import jakarta.persistence.Id
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.boot.autoconfigure.AutoConfigurationPackage
import org.springframework.boot.autoconfigure.AutoConfigurations
import org.springframework.boot.hibernate.autoconfigure.HibernateJpaAutoConfiguration
import org.springframework.boot.jackson.autoconfigure.JacksonAutoConfiguration
import org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.context.annotation.Primary
import tools.jackson.databind.json.JsonMapper
import java.util.UUID

@Entity
class JpaOrder {
    @Id
    @IdKitGenerated
    @field:JsonStringId
    var id: Long? = null
    var item: String? = null
}

@Entity
class JpaInvoice {
    @Id
    @IdKitGenerated("invoiceIds")
    var id: Long? = null
}

/**
 * Runs the real Spring Boot 4 JPA stack — DataSource, Hibernate `EntityManagerFactory`, Jackson —
 * with the idkit auto-configurations, instead of feeding the customizer's map to Hibernate by hand.
 */
class SpringJpaIdKitTest {

    /** Registers this package for entity scanning, as `@SpringBootApplication` would. */
    @Configuration(proxyBeanMethods = false)
    @AutoConfigurationPackage
    class Generators {
        @Bean
        @Primary
        fun orderIds(): IdGenerator<Long> = SnowflakeIdGenerator(workerId = 3, datacenterId = 1)

        @Bean
        fun invoiceIds(): IdGenerator<Long> = SnowflakeIdGenerator(workerId = 4, datacenterId = 1)
    }

    private val runner = ApplicationContextRunner()
        .withConfiguration(
            AutoConfigurations.of(
                DataSourceAutoConfiguration::class.java,
                HibernateJpaAutoConfiguration::class.java,
                JacksonAutoConfiguration::class.java,
                LocalIdKitAutoConfiguration::class.java,
                IdKitHibernateAutoConfiguration::class.java,
                IdKitJacksonAutoConfiguration::class.java,
            ),
        )
        .withPropertyValues(
            "spring.datasource.url=jdbc:h2:mem:${UUID.randomUUID()};DB_CLOSE_DELAY=-1",
            "spring.jpa.hibernate.ddl-auto=create-drop",
        )

    @Test
    fun `entities persisted through the Boot EntityManagerFactory get ids from the right beans`() {
        runner.withUserConfiguration(Generators::class.java).run { context ->
            assertTrue(context.startupFailure == null, "context failed: ${context.startupFailure}")
            val emf = context.getBean(EntityManagerFactory::class.java)
            val em = emf.createEntityManager()
            val (orderId, invoiceId) = try {
                em.transaction.begin()
                val order = JpaOrder().apply { item = "book" }
                val invoice = JpaInvoice()
                em.persist(order)
                em.persist(invoice)
                em.transaction.commit()
                order.id!! to invoice.id!!
            } finally {
                em.close()
            }
            val parser = FlakeIdParser.of(context.getBean("orderIds") as SnowflakeIdGenerator)
            assertEquals(3, parser.workerOf(orderId), "the @Primary bean is the default")
            assertEquals(4, parser.workerOf(invoiceId), "the named bean serves @IdKitGenerated(\"invoiceIds\")")

            val reloaded = emf.createEntityManager().use { it.find(JpaOrder::class.java, orderId) }
            assertEquals("book", reloaded.item)

            // The same entity serialized by the application's JsonMapper keeps every digit.
            val json = context.getBean(JsonMapper::class.java).writeValueAsString(reloaded)
            assertTrue(json.contains("\"id\":\"$orderId\""), json)
        }
    }

    @Configuration(proxyBeanMethods = false)
    @AutoConfigurationPackage
    class ScanOnly

    @Test
    fun `an auto-configured generator of the wrong type fails the context at startup`() {
        runner.withUserConfiguration(ScanOnly::class.java)
            .withPropertyValues("idkit.generator.type=ULID")
            .run { context ->
                // ULID emits String; the Long-typed entities in this package must fail startup.
                val failure = context.startupFailure
                assertNotNull(failure, "a Long identifier must reject a String-emitting generator")
                val messages = generateSequence(failure) { it.cause }.joinToString(" | ") { it.message.orEmpty() }
                assertTrue(messages.contains("emits java.lang.String"), messages)
            }
    }
}
