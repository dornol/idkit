package io.github.dornol.idkit.spring.boot

import io.github.dornol.idkit.IdGenerator
import io.github.dornol.idkit.hibernate.IdKitHibernate
import org.springframework.beans.factory.ListableBeanFactory
import org.springframework.beans.factory.ObjectProvider
import org.springframework.boot.autoconfigure.AutoConfiguration
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.boot.hibernate.autoconfigure.HibernatePropertiesCustomizer
import org.springframework.context.annotation.Bean

/**
 * Hands the application's `IdGenerator` beans to Hibernate so `@IdKitGenerated` identifiers use
 * them:
 *  - [IdKitHibernate.GENERATOR] — the unique `IdGenerator` bean, or the `@Primary` one;
 *  - [IdKitHibernate.GENERATORS] — every `IdGenerator` bean, keyed by bean name, for
 *    `@IdKitGenerated("beanName")`.
 *
 * The beans are resolved when Hibernate builds the `EntityManagerFactory`, and settings already
 * present (from another customizer) are kept. `idkit.hibernate.enabled=false` turns it off.
 *
 * @since 4.0.0
 */
@AutoConfiguration
@ConditionalOnClass(IdKitHibernate::class, HibernatePropertiesCustomizer::class)
@ConditionalOnProperty(prefix = "idkit.hibernate", name = ["enabled"], havingValue = "true", matchIfMissing = true)
class IdKitHibernateAutoConfiguration {
    @Bean
    @ConditionalOnMissingBean(name = ["idKitHibernatePropertiesCustomizer"])
    fun idKitHibernatePropertiesCustomizer(
        generators: ObjectProvider<IdGenerator<*>>,
        beanFactory: ListableBeanFactory,
    ): HibernatePropertiesCustomizer = HibernatePropertiesCustomizer { properties ->
        generators.getIfUnique()?.let { properties.putIfAbsent(IdKitHibernate.GENERATOR, it) }
        val named: Map<String, IdGenerator<*>> = beanFactory.getBeansOfType(IdGenerator::class.java)
        if (named.isNotEmpty()) properties.putIfAbsent(IdKitHibernate.GENERATORS, LinkedHashMap(named))
    }
}
