package io.github.dornol.idkit.encoding

/**
 * Marks a `Long` / `long` field or parameter whose text form is [value] instead of decimal digits.
 *
 * The annotation does nothing on its own. With Spring Boot, `idkit-spring-boot-autoconfigure`
 * registers a formatter for Spring MVC and WebFlux, so a request parameter or path variable such
 * as `@EncodedId @PathVariable id: Long` accepts `/orders/2CbX9r519d2` and rejects a malformed
 * value with `400 Bad Request`. Outside Boot, register `EncodedIdFormatterFactory` (from the same
 * module) on a `FormatterRegistry`.
 *
 * Spring's data binder retries a failed conversion with its default number conversion, so a
 * decimal id that is not a valid encoding (any length other than [LongIdEncoding.length]) still
 * binds as decimal. The encoding shortens ids; it does not hide them.
 *
 * @since 4.0.0
 */
@MustBeDocumented
@Target(AnnotationTarget.FIELD, AnnotationTarget.VALUE_PARAMETER, AnnotationTarget.PROPERTY_GETTER)
@Retention(AnnotationRetention.RUNTIME)
annotation class EncodedId(
    val value: LongIdEncoding = LongIdEncoding.BASE62,
)
