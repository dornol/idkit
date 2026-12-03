package io.github.dornol.idkit.jackson

import com.fasterxml.jackson.annotation.JacksonAnnotation

/**
 * Writes a `Long` id as a JSON string and reads it back from either a string or a number.
 *
 * Snowflake / Flake ids use up to 63 bits, but JavaScript numbers are IEEE-754 doubles that hold
 * integers exactly only up to `2^53 - 1`. A browser that parses `{"id": 1846082910928265216}`
 * silently gets `1846082910928265200` back, so the id no longer matches any row. Writing the id
 * as `{"id": "1846082910928265216"}` keeps every digit.
 *
 * Supported property types:
 *  - `Long` / `long` (nullable or not)
 *  - `long[]` (`LongArray`)
 *  - collections, object arrays, and map values whose element type is `Long`
 *    (`List<Long>`, `Set<Long>`, `Array<Long>`, `Map<String, Long>`, ...)
 *
 * Anything else fails when Jackson builds the (de)serializer, so a misplaced annotation is
 * reported instead of being ignored.
 *
 * Reading accepts a JSON integer or a string in canonical decimal form (`"123"`, `"-5"`); it
 * rejects floats, blanks, signs other than a leading `-`, leading zeros, and values outside the
 * `Long` range. Strings are accepted even when the mapper disables scalar coercion.
 *
 * **Requires [IdKitJacksonModule]** to be added to the mapper (Spring Boot registers it
 * automatically through `idkit-spring-boot-autoconfigure`). Without the module the annotation has
 * no effect.
 *
 * @since 4.0.0
 */
@JacksonAnnotation
@MustBeDocumented
@Retention(AnnotationRetention.RUNTIME)
@Target(
    AnnotationTarget.FIELD,
    AnnotationTarget.FUNCTION,
    AnnotationTarget.PROPERTY_GETTER,
    AnnotationTarget.PROPERTY_SETTER,
    AnnotationTarget.VALUE_PARAMETER,
)
annotation class JsonStringId
