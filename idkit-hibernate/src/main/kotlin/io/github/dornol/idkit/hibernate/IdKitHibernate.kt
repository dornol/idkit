package io.github.dornol.idkit.hibernate

import io.github.dornol.idkit.IdGenerator

/**
 * Hibernate setting names read by [IdKitGenerated], and a helper for building them.
 *
 * Settings hold generator *instances*, so pass them through an API that accepts objects — for
 * example `StandardServiceRegistryBuilder.applySetting`, the properties map given to
 * `Persistence.createEntityManagerFactory`, or Spring Boot's `HibernatePropertiesCustomizer`
 * (which `idkit-spring-boot-autoconfigure` registers for you):
 *
 * ```kotlin
 * val registry = StandardServiceRegistryBuilder()
 *     .applySettings(IdKitHibernate.settings(snowflake, mapOf("orderIds" to orderIds)))
 *     .build()
 * ```
 *
 * @since 4.0.0
 */
object IdKitHibernate {
    /** The [IdGenerator] used by `@IdKitGenerated` without a name. */
    const val GENERATOR: String = "idkit.hibernate.generator"

    /** A `Map<String, IdGenerator<*>>` of generators selectable by `@IdKitGenerated("name")`. */
    const val GENERATORS: String = "idkit.hibernate.generators"

    /**
     * Builds the settings map for a default generator and/or named generators. Either may be
     * omitted; at least one is required for `@IdKitGenerated` to resolve anything.
     */
    @JvmStatic
    @JvmOverloads
    fun settings(
        defaultGenerator: IdGenerator<*>?,
        namedGenerators: Map<String, IdGenerator<*>> = emptyMap(),
    ): Map<String, Any> = buildMap {
        defaultGenerator?.let { put(GENERATOR, it) }
        if (namedGenerators.isNotEmpty()) put(GENERATORS, LinkedHashMap(namedGenerators))
    }
}
