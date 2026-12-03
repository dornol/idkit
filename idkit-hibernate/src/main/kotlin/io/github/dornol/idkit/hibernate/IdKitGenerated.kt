package io.github.dornol.idkit.hibernate

import org.hibernate.annotations.IdGeneratorType

/**
 * Assigns an entity identifier from an idkit [io.github.dornol.idkit.IdGenerator] when the entity
 * is persisted.
 *
 * ```kotlin
 * @Entity
 * class Order(
 *     @Id @IdKitGenerated
 *     var id: Long? = null,
 * )
 * ```
 *
 * The generator instance is looked up in the Hibernate settings, so it is shared with the rest of
 * the application (one Snowflake generator, one worker lease) instead of being created per entity:
 *  - [value] empty — the generator in [IdKitHibernate.GENERATOR], or the only entry of
 *    [IdKitHibernate.GENERATORS] when exactly one is registered.
 *  - [value] set — the entry with that name in [IdKitHibernate.GENERATORS].
 *
 * With `idkit-spring-boot-autoconfigure` both settings are filled from the application context:
 * the unique (or `@Primary`) `IdGenerator` bean and every `IdGenerator` bean by bean name.
 *
 * The identifier's Java type must match what the generator emits — `Long`/`long` for Snowflake
 * and Flake, `java.util.UUID` for UUID v7, `String` for ULID and NanoID. A mismatch is reported
 * when the `SessionFactory` starts if the generator's type is known statically, otherwise on the
 * first insert.
 *
 * @property value name of the generator in [IdKitHibernate.GENERATORS]; empty for the default.
 * @since 4.0.0
 */
@IdGeneratorType(IdKitIdentifierGenerator::class)
@MustBeDocumented
@Retention(AnnotationRetention.RUNTIME)
@Target(AnnotationTarget.FIELD, AnnotationTarget.FUNCTION, AnnotationTarget.PROPERTY_GETTER)
annotation class IdKitGenerated(val value: String = "")
